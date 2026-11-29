package puntoagil.dto;

import puntoagil.entity.Respaldo;

import java.time.LocalDateTime;

public record RespaldoDto(
        Long id,
        String nombreArchivo,
        Long tamanoBytes,
        Respaldo.Tipo tipo,
        Respaldo.Estado estado,
        String mensajeError,
        String creadoPor,
        LocalDateTime fechaCreacion) {

    public static RespaldoDto de(Respaldo r) {
        return new RespaldoDto(r.getId(), r.getNombreArchivo(), r.getTamanoBytes(), r.getTipo(),
                r.getEstado(), r.getMensajeError(), r.getCreadoPor(), r.getFechaCreacion());
    }
}