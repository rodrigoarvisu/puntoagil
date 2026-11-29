package puntoagil.service;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import puntoagil.config.RespaldoProperties;
import puntoagil.dto.RespaldoDto;
import puntoagil.entity.Respaldo;
import puntoagil.repository.RespaldoRepository;

@Service
public class RespaldoService {

    private static final Logger log = LoggerFactory.getLogger(RespaldoService.class);
    private static final DateTimeFormatter FORMATO = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

    public record Descarga(Resource recurso, String nombre) {}

    private final RespaldoRepository repo;
    private final RespaldoProperties props;
    private final ReentrantLock lock = new ReentrantLock();

    private final String host;
    private final String puerto;
    private final String baseDatos;
    private final String dbUsuario;
    private final String dbPassword;

    public RespaldoService(RespaldoRepository repo,
                           RespaldoProperties props,
                           @Value("${spring.datasource.url}") String url,
                           @Value("${spring.datasource.username}") String dbUsuario,
                           @Value("${spring.datasource.password}") String dbPassword) {
        this.repo = repo;
        this.props = props;
        this.dbUsuario = dbUsuario;
        this.dbPassword = dbPassword;

        // jdbc:postgresql://host:5432/base  ->  postgresql://host:5432/base
        URI uri = URI.create(url.substring("jdbc:".length()));
        this.host = uri.getHost();
        this.puerto = String.valueOf(uri.getPort() == -1 ? 5432 : uri.getPort());
        this.baseDatos = uri.getPath().substring(1);
    }

    /* ───────── Consultas ───────── */

    public List<RespaldoDto> listar() {
        return repo.findAllByOrderByFechaCreacionDesc().stream().map(RespaldoDto::de).toList();
    }

    public Descarga descargar(Long id) {
        Respaldo r = buscar(id);
        Path archivo = archivoDe(r);
        if (r.getEstado() != Respaldo.Estado.COMPLETADO || !Files.isRegularFile(archivo)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "El archivo del respaldo no está disponible.");
        }
        return new Descarga(new FileSystemResource(archivo), r.getNombreArchivo());
    }

    /* ───────── Crear ───────── */

    public RespaldoDto crear(String usuario) {
        return crear(Respaldo.Tipo.MANUAL, usuario);
    }

    private RespaldoDto crear(Respaldo.Tipo tipo, String usuario) {
        if (!lock.tryLock()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Ya hay un respaldo o restauración en curso.");
        }
        try {
            Respaldo r = generar(tipo, usuario);
            if (r.getEstado() == Respaldo.Estado.ERROR) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "No se pudo generar el respaldo.");
            }
            if (tipo == Respaldo.Tipo.AUTOMATICO) aplicarRetencion();
            return RespaldoDto.de(r);
        } finally {
            lock.unlock();
        }
    }

    /** Ejecuta pg_dump y registra el resultado. Se asume que el lock ya está tomado. */
    private Respaldo generar(Respaldo.Tipo tipo, String usuario) {
        String sufijo = tipo == Respaldo.Tipo.PRE_RESTAURACION ? "_pre-restauracion" : "";
        String nombre = "respaldo_" + LocalDateTime.now().format(FORMATO) + sufijo + ".dump";

        Respaldo r = new Respaldo();
        r.setNombreArchivo(nombre);
        r.setTipo(tipo);
        r.setEstado(Respaldo.Estado.EN_PROCESO);
        r.setCreadoPor(usuario);
        r = repo.save(r);

        Path destino = null;
        try {
            destino = directorio().resolve(nombre);
            ejecutar(List.of(
                    bin("pg_dump"),
                    "-h", host, "-p", puerto, "-U", dbUsuario,
                    "-Fc", "--no-owner",
                    "-T", "respaldos",          // el historial no se incluye: sobrevive a las restauraciones
                    "-f", destino.toString(),
                    baseDatos));
            r.setTamanoBytes(Files.size(destino));
            r.setEstado(Respaldo.Estado.COMPLETADO);
        } catch (Exception e) {
            log.error("Falló el respaldo {}", nombre, e);
            borrarSilencioso(destino);
            r.setEstado(Respaldo.Estado.ERROR);
            r.setMensajeError(recortar(e.getMessage()));
        }
        return repo.save(r);
    }

    @Scheduled(cron = "${respaldos.cron:-}", zone = "${respaldos.zona:America/Mexico_City}")
    public void respaldoAutomatico() {
        try {
            crear(Respaldo.Tipo.AUTOMATICO, "sistema");
        } catch (Exception e) {
            log.warn("Respaldo automático no realizado: {}", e.getMessage());
        }
    }

    /* ───────── Restaurar ───────── */

    public void restaurar(Long id, String usuario) {
        Respaldo r = buscar(id);
        Path archivo = archivoDe(r);
        if (r.getEstado() != Respaldo.Estado.COMPLETADO || !Files.isRegularFile(archivo)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "El respaldo no está disponible para restaurar.");
        }
        if (!lock.tryLock()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Ya hay un respaldo o restauración en curso.");
        }
        try {
            // 1) Red de seguridad: respaldo del estado actual antes de tocar nada
            Respaldo seguridad = generar(Respaldo.Tipo.PRE_RESTAURACION, usuario);
            if (seguridad.getEstado() != Respaldo.Estado.COMPLETADO) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "No se pudo crear el respaldo de seguridad previo. No se restauró nada.");
            }
            // 2) Restauración atómica: si algo falla, se revierte todo
            try {
                ejecutar(List.of(
                        bin("pg_restore"),
                        "-h", host, "-p", puerto, "-U", dbUsuario,
                        "-d", baseDatos,
                        "--clean", "--if-exists", "--no-owner",
                        "--single-transaction", "--exit-on-error",
                        archivo.toString()));
            } catch (IOException e) {
                log.error("Falló la restauración de {}", r.getNombreArchivo(), e);
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "La restauración falló y no se aplicó ningún cambio.");
            }
        } finally {
            lock.unlock();
        }
    }

    /* ───────── Eliminar ───────── */

    public void eliminar(Long id) {
        Respaldo r = buscar(id);
        if (r.getEstado() == Respaldo.Estado.EN_PROCESO) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "El respaldo aún está en proceso.");
        }
        borrarSilencioso(archivoDe(r));
        repo.delete(r);
    }

    private void aplicarRetencion() {
        if (props.getRetener() <= 0) return;
        repo.findByTipoAndEstadoOrderByFechaCreacionDesc(Respaldo.Tipo.AUTOMATICO, Respaldo.Estado.COMPLETADO)
                .stream()
                .skip(props.getRetener())
                .forEach(viejo -> {
                    borrarSilencioso(archivoDe(viejo));
                    repo.delete(viejo);
                });
    }

    /** Si el servidor se cayó a medio respaldo, esos registros quedaron "EN_PROCESO" para siempre. */
    @EventListener(ApplicationReadyEvent.class)
    public void marcarInterrumpidos() {
        repo.findByEstado(Respaldo.Estado.EN_PROCESO).forEach(r -> {
            r.setEstado(Respaldo.Estado.ERROR);
            r.setMensajeError("Interrumpido por un reinicio del servidor.");
            repo.save(r);
        });
    }

    /* ───────── Utilidades ───────── */

    private Respaldo buscar(Long id) {
        return repo.findById(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Respaldo no encontrado."));
    }

    private Path directorio() throws IOException {
        Path dir = props.getDirectorio().toAbsolutePath().normalize();
        Files.createDirectories(dir);
        return dir;
    }

    /** Resuelve el archivo y garantiza que quede dentro de la carpeta de respaldos. */
    private Path archivoDe(Respaldo r) {
        Path dir = props.getDirectorio().toAbsolutePath().normalize();
        Path archivo = dir.resolve(r.getNombreArchivo()).normalize();
        if (!archivo.startsWith(dir)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Ruta de archivo inválida.");
        }
        return archivo;
    }

    private String bin(String programa) {
        String carpeta = props.getPgBin();
        return (carpeta == null || carpeta.isBlank()) ? programa : Path.of(carpeta).resolve(programa).toString();
    }

    private void ejecutar(List<String> comando) throws IOException {
        Path errores = Files.createTempFile("pg-", ".log");
        try {
            ProcessBuilder pb = new ProcessBuilder(comando);   // argumentos separados: sin inyección de comandos

            if (dbPassword != null && !dbPassword.isBlank()) {
                pb.environment().put("PGPASSWORD", dbPassword);    // la contraseña no aparece en la línea de comandos
            }
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(errores.toFile());
            Process p = pb.start();
            try {
                if (!p.waitFor(props.getTimeoutMinutos(), TimeUnit.MINUTES)) {
                    p.destroyForcibly();
                    throw new IOException("Tiempo de espera agotado.");
                }
            } catch (InterruptedException e) {
                p.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new IOException("Operación interrumpida.", e);
            }
            if (p.exitValue() != 0) {
                throw new IOException(new String(Files.readAllBytes(errores), Charset.defaultCharset()).strip());
            }
        } finally {
            Files.deleteIfExists(errores);
        }
    }

    private void borrarSilencioso(Path archivo) {
        if (archivo == null) return;
        try {
            Files.deleteIfExists(archivo);
        } catch (IOException e) {
            log.warn("No se pudo borrar {}", archivo, e);
        }
    }

    private String recortar(String mensaje) {
        if (mensaje == null) return "Error desconocido.";
        return mensaje.length() > 1900 ? mensaje.substring(0, 1900) : mensaje;
    }
}