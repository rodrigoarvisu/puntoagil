package puntoagil.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import puntoagil.entity.Respaldo;

public interface RespaldoRepository extends JpaRepository<Respaldo, Long> {

    List<Respaldo> findAllByOrderByFechaCreacionDesc();

    List<Respaldo> findByTipoAndEstadoOrderByFechaCreacionDesc(Respaldo.Tipo tipo, Respaldo.Estado estado);

    List<Respaldo> findByEstado(Respaldo.Estado estado);
}