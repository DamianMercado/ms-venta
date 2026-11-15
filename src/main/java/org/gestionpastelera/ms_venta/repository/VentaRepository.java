package org.gestionpastelera.ms_venta.repository;

import jakarta.persistence.LockModeType;
import org.gestionpastelera.ms_venta.enums.EstadoVenta;
import org.gestionpastelera.ms_venta.model.Venta;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface VentaRepository extends JpaRepository<Venta, Long> {

    @Override
    @EntityGraph(attributePaths = "detalles")
    List<Venta> findAll();

    @Override
    @EntityGraph(attributePaths = "detalles")
    Optional<Venta> findById(Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT v FROM Venta v LEFT JOIN FETCH v.detalles WHERE v.id = :id")
    Optional<Venta> findByIdConLock(@Param("id") Long id);

    @EntityGraph(attributePaths = "detalles")
    List<Venta> findByEstadoVenta(EstadoVenta estadoVenta);

    @EntityGraph(attributePaths = "detalles")
    List<Venta> findByClienteRutOrderByFechaVentaDesc(String clienteRut);

    @Query("SELECT COUNT(v), COALESCE(SUM(v.totalVenta), 0) FROM Venta v " +
           "WHERE v.estadoVenta = :estadoPagada AND v.fechaVenta >= :inicio AND v.fechaVenta < :fin")
    List<Object[]> obtenerEstadisticasPeriodo(
            @Param("estadoPagada") EstadoVenta estadoPagada,
            @Param("inicio") LocalDateTime inicio,
            @Param("fin") LocalDateTime fin
    );

    @Query("SELECT d.codigoPastel, d.nombrePastel, SUM(d.cantidad), SUM(d.subtotal) " +
           "FROM DetalleVenta d " +
           "WHERE d.venta.estadoVenta = :estadoPagada " +
           "AND (:desde IS NULL OR d.venta.fechaVenta >= :desde) " +
           "AND (:hasta IS NULL OR d.venta.fechaVenta < :hasta) " +
           "GROUP BY d.codigoPastel, d.nombrePastel " +
           "ORDER BY SUM(d.cantidad) DESC")
    List<Object[]> obtenerRankingPasteles(
            @Param("estadoPagada") EstadoVenta estadoPagada,
            @Param("desde") LocalDateTime desde,
            @Param("hasta") LocalDateTime hasta,
            Pageable pageable
    );
}
