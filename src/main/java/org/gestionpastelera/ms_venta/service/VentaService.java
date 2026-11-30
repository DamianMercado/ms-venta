package org.gestionpastelera.ms_venta.service;

import feign.FeignException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.gestionpastelera.ms_venta.client.CatalogoClient;
import org.gestionpastelera.ms_venta.client.InventarioClient;
import org.gestionpastelera.ms_venta.client.dto.ItemStockClientRequest;
import org.gestionpastelera.ms_venta.client.dto.MovimientoStockBulkClientRequest;
import org.gestionpastelera.ms_venta.client.dto.PastelClientResponse;
import org.gestionpastelera.ms_venta.dto.request.ActualizarEstadoVentaRequest;
import org.gestionpastelera.ms_venta.dto.request.DetalleVentaRequest;
import org.gestionpastelera.ms_venta.dto.request.VentaRequest;
import org.gestionpastelera.ms_venta.dto.response.RankingPastelResponse;
import org.gestionpastelera.ms_venta.dto.response.ResumenVentasResponse;
import org.gestionpastelera.ms_venta.dto.response.VentaResponse;
import org.gestionpastelera.ms_venta.enums.EstadoVenta;
import org.gestionpastelera.ms_venta.event.SqsEventPublisher;
import org.gestionpastelera.ms_venta.mapper.VentaMapper;
import org.gestionpastelera.ms_venta.model.DetalleVenta;
import org.gestionpastelera.ms_venta.model.Venta;
import org.gestionpastelera.ms_venta.repository.VentaRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class VentaService {

    private final VentaRepository ventaRepository;
    private final VentaMapper ventaMapper;
    private final InventarioClient inventarioClient;
    private final CatalogoClient catalogoClient;
    private final TransactionTemplate transactionTemplate;
    private final SqsEventPublisher sqsEventPublisher;

    private static final Pattern MESSAGE_PATTERN = Pattern.compile("\"message\"\\s*:\\s*\"([^\"]*)\"");

    @Transactional(readOnly = true)
    public List<VentaResponse> listarVentas(EstadoVenta estado) {
        List<Venta> ventas;
        if (estado != null) {
            ventas = ventaRepository.findByEstadoVenta(estado);
        } else {
            ventas = ventaRepository.findAll();
        }
        return ventaMapper.toResponseList(ventas);
    }

    @Transactional(readOnly = true)
    public VentaResponse obtenerVentaPorId(Long id) {
        Venta venta = ventaRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No se encontró la venta con ID: " + id));
        return ventaMapper.toResponse(venta);
    }

    @Transactional(readOnly = true)
    public List<VentaResponse> obtenerVentasPorCliente(String clienteRut) {
        List<Venta> ventas = ventaRepository.findByClienteRutOrderByFechaVentaDesc(clienteRut.trim().toUpperCase());
        return ventaMapper.toResponseList(ventas);
    }

    public VentaResponse crearVenta(VentaRequest request, String vendedorRut) {
        // Consolidar cantidades por código
        Map<String, Integer> cantidadesPorCodigo = new LinkedHashMap<>();
        for (DetalleVentaRequest item : request.getItems()) {
            cantidadesPorCodigo.merge(item.getCodigoPastel().trim(), item.getCantidad(), Integer::sum);
        }

        List<String> codigos = new ArrayList<>(cantidadesPorCodigo.keySet());

        // Validar productos en ms-catalogo en una única llamada bulk (sin N+1 HTTP)
        List<PastelClientResponse> pastelesCatalogo;
        try {
            pastelesCatalogo = catalogoClient.obtenerPorCodigosBulk(codigos);
        } catch (FeignException e) {
            throw translateFeignException(e, "consultar catálogo de productos");
        }

        Map<String, PastelClientResponse> pastelesPorCodigo = new LinkedHashMap<>();
        if (pastelesCatalogo != null) {
            for (PastelClientResponse pastel : pastelesCatalogo) {
                if (pastel != null && pastel.getCodigoPastel() != null) {
                    pastelesPorCodigo.put(pastel.getCodigoPastel(), pastel);
                }
            }
        }

        for (String codigo : codigos) {
            PastelClientResponse pastel = pastelesPorCodigo.get(codigo);
            if (pastel == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "El producto con código '" + codigo + "' no existe en el catálogo");
            }
            if (Boolean.FALSE.equals(pastel.getActivo())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "El producto '" + codigo + "' no se encuentra activo para la venta");
            }
        }

        // Consultar stock en ms-inventario
        Map<String, Integer> stockMap;
        try {
            stockMap = inventarioClient.consultarStockBulk(codigos);
        } catch (FeignException e) {
            throw translateFeignException(e, "consultar stock");
        }

        for (Map.Entry<String, Integer> entry : cantidadesPorCodigo.entrySet()) {
            String codigo = entry.getKey();
            int solicitado = entry.getValue();
            int disponible = stockMap != null ? stockMap.getOrDefault(codigo, 0) : 0;

            if (solicitado > disponible) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.format(
                        "Stock insuficiente para el producto '%s'. Disponible: %d, solicitado: %d",
                        codigo, disponible, solicitado
                ));
            }
        }

        // Construir detalles y calcular total
        BigDecimal totalVenta = BigDecimal.ZERO;
        List<DetalleVenta> detalles = new ArrayList<>();

        for (Map.Entry<String, Integer> entry : cantidadesPorCodigo.entrySet()) {
            String codigo = entry.getKey();
            Integer cantidad = entry.getValue();
            PastelClientResponse pastel = pastelesPorCodigo.get(codigo);

            BigDecimal precioOficial = pastel.getPrecioVenta();
            BigDecimal subtotal = precioOficial.multiply(BigDecimal.valueOf(cantidad));
            totalVenta = totalVenta.add(subtotal);

            DetalleVenta detalle = DetalleVenta.builder()
                    .codigoPastel(codigo)
                    .nombrePastel(pastel.getNombre())
                    .cantidad(cantidad)
                    .precioUnitario(precioOficial)
                    .subtotal(subtotal)
                    .build();
            detalles.add(detalle);
        }

        final BigDecimal totalCalculado = totalVenta;

        // TX1: Guardar venta en BD y liberar conexión Hikari antes de invocar ms-inventario
        VentaResponse ventaResponse = transactionTemplate.execute(status -> {
            Venta venta = Venta.builder()
                    .fechaVenta(LocalDateTime.now())
                    .clienteRut(request.getClienteRut().trim().toUpperCase())
                    .clienteNombre(request.getClienteNombre().trim())
                    .vendedorRut(vendedorRut)
                    .totalVenta(totalCalculado)
                    .estadoVenta(EstadoVenta.PENDIENTE_PAGO)
                    .notas(request.getNotas() != null ? request.getNotas().trim() : null)
                    .build();

            for (DetalleVenta det : detalles) {
                venta.addDetalle(det);
            }

            Venta ventaGuardada = ventaRepository.save(venta);
            return ventaMapper.toResponse(ventaGuardada);
        });

        if (ventaResponse == null) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "No se pudo registrar la venta");
        }

        // Llamada HTTP fuera de la transacción JPA con compensación explícita si falla
        List<ItemStockClientRequest> itemsParaDescontar = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : cantidadesPorCodigo.entrySet()) {
            itemsParaDescontar.add(ItemStockClientRequest.builder()
                    .codigoPastel(entry.getKey())
                    .cantidad(entry.getValue())
                    .build());
        }

        MovimientoStockBulkClientRequest movimientoReq = MovimientoStockBulkClientRequest.builder()
                .motivo("VENTA #" + ventaResponse.getId())
                .items(itemsParaDescontar)
                .build();

        try {
            inventarioClient.descontarStockBulk(movimientoReq);
        } catch (FeignException e) {
            compensarVentaFallida(ventaResponse.getId());
            throw translateFeignException(e, "descontar stock");
        } catch (RuntimeException e) {
            compensarVentaFallida(ventaResponse.getId());
            throw e;
        }

        log.info("Venta #{} registrada exitosamente por {}", ventaResponse.getId(), vendedorRut);

        List<Map<String, Object>> itemsResumen = new ArrayList<>();
        for (DetalleVenta det : detalles) {
            Map<String, Object> itemMap = new LinkedHashMap<>();
            itemMap.put("codigoPastel", det.getCodigoPastel());
            itemMap.put("nombrePastel", det.getNombrePastel());
            itemMap.put("cantidad", det.getCantidad());
            itemMap.put("precioUnitario", det.getPrecioUnitario());
            itemMap.put("subtotal", det.getSubtotal());
            itemsResumen.add(itemMap);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ventaId", ventaResponse.getId());
        payload.put("clienteRut", ventaResponse.getClienteRut());
        payload.put("clienteNombre", ventaResponse.getClienteNombre());
        payload.put("vendedorRut", vendedorRut);
        payload.put("totalVenta", ventaResponse.getTotalVenta());
        payload.put("estadoVenta", ventaResponse.getEstadoVenta() != null ? ventaResponse.getEstadoVenta().name() : EstadoVenta.PENDIENTE_PAGO.name());
        payload.put("fechaVenta", ventaResponse.getFechaVenta() != null ? ventaResponse.getFechaVenta().toString() : LocalDateTime.now().toString());
        payload.put("cantidadItems", itemsResumen.size());
        payload.put("items", itemsResumen);
        sqsEventPublisher.publicarEvento("VENTA_CREADA", payload);

        return ventaResponse;
    }

    private void compensarVentaFallida(Long ventaId) {
        try {
            transactionTemplate.executeWithoutResult(status -> ventaRepository.deleteById(ventaId));
            log.warn("Compensación ejecutada: venta #{} eliminada tras fallo al descontar stock", ventaId);
        } catch (Exception ex) {
            log.error("Error al compensar venta #{}: {}", ventaId, ex.getMessage(), ex);
        }
    }

    @Transactional
    public VentaResponse actualizarEstado(Long id, ActualizarEstadoVentaRequest request) {
        EstadoVenta nuevoEstado = request.getEstado();

        if (nuevoEstado == EstadoVenta.ANULADA) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No se permite anular la venta mediante este endpoint. Use PATCH /api/v1/ventas/{id}/anular");
        }

        Venta venta = ventaRepository.findByIdConLock(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No se encontró la venta con ID: " + id));

        if (venta.getEstadoVenta() == nuevoEstado) {
            return ventaMapper.toResponse(venta);
        }

        if (venta.getEstadoVenta() == EstadoVenta.ANULADA) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No se puede modificar una venta que ya se encuentra ANULADA");
        }

        venta.setEstadoVenta(nuevoEstado);
        Venta ventaActualizada = ventaRepository.save(venta);
        log.info("Venta #{} cambió a estado {}", id, nuevoEstado);

        return ventaMapper.toResponse(ventaActualizada);
    }

    @Transactional
    public VentaResponse anularVenta(Long id) {
        Venta venta = ventaRepository.findByIdConLock(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No se encontró la venta con ID: " + id));

        if (venta.getEstadoVenta() != EstadoVenta.PENDIENTE_PAGO) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.format(
                    "Solo se pueden anular ventas en estado PENDIENTE_PAGO. El estado actual es %s",
                    venta.getEstadoVenta()
            ));
        }

        // Reintegrar stock en ms-inventario
        Map<String, Integer> cantidadesPorCodigo = new LinkedHashMap<>();
        for (DetalleVenta det : venta.getDetalles()) {
            cantidadesPorCodigo.merge(det.getCodigoPastel(), det.getCantidad(), Integer::sum);
        }

        List<ItemStockClientRequest> itemsParaReintegrar = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : cantidadesPorCodigo.entrySet()) {
            itemsParaReintegrar.add(ItemStockClientRequest.builder()
                    .codigoPastel(entry.getKey())
                    .cantidad(entry.getValue())
                    .build());
        }

        MovimientoStockBulkClientRequest movimientoReq = MovimientoStockBulkClientRequest.builder()
                .motivo("ANULACION VENTA #" + id)
                .items(itemsParaReintegrar)
                .build();

        try {
            inventarioClient.reintegrarStockBulk(movimientoReq);
        } catch (FeignException e) {
            throw translateFeignException(e, "reintegrar stock por anulación");
        }

        venta.setEstadoVenta(EstadoVenta.ANULADA);
        Venta ventaAnulada = ventaRepository.save(venta);
        log.info("Venta #{} anulada con éxito y stock reintegrado en bodega", id);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ventaId", ventaAnulada.getId());
        payload.put("clienteRut", ventaAnulada.getClienteRut());
        payload.put("clienteNombre", ventaAnulada.getClienteNombre());
        payload.put("totalVenta", ventaAnulada.getTotalVenta());
        payload.put("itemsReintegrados", cantidadesPorCodigo);
        sqsEventPublisher.publicarEvento("VENTA_ANULADA", payload);

        return ventaMapper.toResponse(ventaAnulada);
    }

    @Transactional(readOnly = true)
    public ResumenVentasResponse obtenerEstadisticasDiarias(LocalDate fecha) {
        LocalDate fechaConsulta = fecha != null ? fecha : LocalDate.now();
        LocalDateTime inicio = fechaConsulta.atStartOfDay();
        LocalDateTime fin = fechaConsulta.plusDays(1).atStartOfDay();

        return calcularResumenPeriodo(fechaConsulta.toString(), inicio, fin);
    }

    @Transactional(readOnly = true)
    public ResumenVentasResponse obtenerEstadisticasMensuales(Integer anio, Integer mes) {
        if (mes != null && (mes < 1 || mes > 12)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El mes debe estar entre 1 y 12");
        }

        YearMonth ym;
        if (anio != null || mes != null) {
            int y = anio != null ? anio : LocalDate.now().getYear();
            int m = mes != null ? mes : LocalDate.now().getMonthValue();
            ym = YearMonth.of(y, m);
        } else {
            ym = YearMonth.now();
        }

        LocalDateTime inicio = ym.atDay(1).atStartOfDay();
        LocalDateTime fin = ym.plusMonths(1).atDay(1).atStartOfDay();

        return calcularResumenPeriodo(ym.toString(), inicio, fin);
    }

    @Transactional(readOnly = true)
    public List<RankingPastelResponse> obtenerRankingPasteles(Integer limite, LocalDate desde, LocalDate hasta) {
        int limit = (limite != null && limite > 0) ? limite : 10;
        LocalDateTime fechaDesde = desde != null ? desde.atStartOfDay() : null;
        LocalDateTime fechaHasta = hasta != null ? hasta.plusDays(1).atStartOfDay() : null;

        List<Object[]> resultados = ventaRepository.obtenerRankingPasteles(
                EstadoVenta.PAGADA,
                fechaDesde,
                fechaHasta,
                PageRequest.of(0, limit)
        );

        List<RankingPastelResponse> ranking = new ArrayList<>();
        for (Object[] row : resultados) {
            String codigo = (String) row[0];
            String nombre = (String) row[1];
            Long cantidad = row[2] != null ? ((Number) row[2]).longValue() : 0L;
            BigDecimal total = row[3] != null ? (BigDecimal) row[3] : BigDecimal.ZERO;

            ranking.add(RankingPastelResponse.builder()
                    .codigoPastel(codigo)
                    .nombrePastel(nombre)
                    .cantidadVendida(cantidad)
                    .totalVendido(total)
                    .build());
        }

        return ranking;
    }

    private ResumenVentasResponse calcularResumenPeriodo(String periodo, LocalDateTime inicio, LocalDateTime fin) {
        List<Object[]> stats = ventaRepository.obtenerEstadisticasPeriodo(EstadoVenta.PAGADA, inicio, fin);
        long cantidadVentas = 0L;
        BigDecimal totalVendido = BigDecimal.ZERO;

        if (stats != null && !stats.isEmpty()) {
            Object[] row = stats.get(0);
            if (row != null) {
                cantidadVentas = row[0] != null ? ((Number) row[0]).longValue() : 0L;
                totalVendido = row[1] != null ? (BigDecimal) row[1] : BigDecimal.ZERO;
            }
        }

        BigDecimal ticketPromedio = cantidadVentas > 0
                ? totalVendido.divide(BigDecimal.valueOf(cantidadVentas), 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;

        return ResumenVentasResponse.builder()
                .periodo(periodo)
                .cantidadVentas(cantidadVentas)
                .totalVendido(totalVendido)
                .ticketPromedio(ticketPromedio)
                .build();
    }

    private RuntimeException translateFeignException(FeignException e, String operacion) {
        int status = e.status();
        if (status == 404) {
            return new ResponseStatusException(HttpStatus.NOT_FOUND, "Recurso no encontrado al " + operacion);
        }
        if (status == 400 || status == 409) {
            String body = e.contentUTF8();
            if (body != null) {
                Matcher matcher = MESSAGE_PATTERN.matcher(body);
                if (matcher.find()) {
                    return new ResponseStatusException(HttpStatus.BAD_REQUEST, matcher.group(1));
                }
            }
            return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Error al " + operacion + ": " + e.getMessage());
        }
        if (status == 401 || status == 403) {
            return new ResponseStatusException(HttpStatus.BAD_REQUEST, "El servicio remoto rechazó la autorización del usuario actual al " + operacion);
        }
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Servicio externo no disponible para " + operacion + ": " + e.getMessage());
    }
}
