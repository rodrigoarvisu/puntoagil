package puntoagil.config;

import java.nio.file.Path;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "respaldos")
public class RespaldoProperties {

    private Path directorio = Path.of("respaldos");
    private String pgBin = "";
    private int retener = 10;
    private int timeoutMinutos = 10;

    public Path getDirectorio() { return directorio; }
    public void setDirectorio(Path directorio) { this.directorio = directorio; }

    public String getPgBin() { return pgBin; }
    public void setPgBin(String pgBin) { this.pgBin = pgBin; }

    public int getRetener() { return retener; }
    public void setRetener(int retener) { this.retener = retener; }

    public int getTimeoutMinutos() { return timeoutMinutos; }
    public void setTimeoutMinutos(int timeoutMinutos) { this.timeoutMinutos = timeoutMinutos; }
}