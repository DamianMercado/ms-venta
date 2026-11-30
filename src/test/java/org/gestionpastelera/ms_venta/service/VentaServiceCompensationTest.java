package org.gestionpastelera.ms_venta.service;

import feign.FeignException;
import feign.Request;
import org.gestionpastelera.ms_venta.client.CatalogoClient;
import org.gestionpastelera.ms_venta.client.InventarioClient;
import org.gestionpastelera.ms_venta.client.dto.PastelClientResponse;
import org.gestionpastelera.ms_venta.dto.request.DetalleVentaRequest;
import org.gestionpastelera.ms_venta.dto.request.VentaRequest;
import org.gestionpastelera.ms_venta.dto.response.VentaResponse;
import org.gestionpastelera.ms_venta.enums.EstadoVenta;
import org.gestionpastelera.ms_venta.event.SqsEventPublisher;
import org.gestionpastelera.ms_venta.mapper.VentaMapper;
import org.gestionpastelera.ms_venta.model.Venta;
import org.gestionpastelera.ms_venta.repository.VentaRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class VentaServiceCompensationTest {

    @Mock
    private VentaRepository ventaRepository;
    @Mock
    private VentaMapper ventaMapper;
    @Mock
    private InventarioClient inventarioClient;
    @Mock
    private CatalogoClient catalogoClient;
    @Mock
    private TransactionTemplate transactionTemplate;
    @Mock
    private SqsEventPublisher sqsEventPublisher;

    private VentaService ventaService;

    @BeforeEach
    void setUp() {
        ventaService = new VentaService(ventaRepository, ventaMapper, inventarioClient, catalogoClient, transactionTemplate, sqsEventPublisher);
    }

    @Test
    void usaCatalogoBulkYCompensaVentaSiFallaDescuentoEnInventario() {
        PastelClientResponse pastel = PastelClientResponse.builder()
                .id(1L)
                .codigoPastel("PAS-001")
                .nombre("Torta Tres Leches")
                .precioVenta(new BigDecimal("18900"))
                .activo(true)
                .build();

        when(catalogoClient.obtenerPorCodigosBulk(List.of("PAS-001"))).thenReturn(List.of(pastel));
        when(inventarioClient.consultarStockBulk(List.of("PAS-001"))).thenReturn(Map.of("PAS-001", 5));

        Venta saved = Venta.builder().id(77L).clienteRut("44444444-4").estadoVenta(EstadoVenta.PENDIENTE_PAGO).build();
        when(ventaRepository.save(any(Venta.class))).thenReturn(saved);
        when(ventaMapper.toResponse(saved)).thenReturn(VentaResponse.builder()
                .id(77L)
                .clienteRut("44444444-4")
                .totalVenta(new BigDecimal("18900"))
                .estadoVenta(EstadoVenta.PENDIENTE_PAGO)
                .build());

        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Consumer<TransactionStatus> action = inv.getArgument(0);
            action.accept(mock(TransactionStatus.class));
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());

        Request dummyReq = Request.create(Request.HttpMethod.POST, "/api/v1/inventario/descontar-bulk",
                Collections.emptyMap(), null, StandardCharsets.UTF_8, null);
        doThrow(new FeignException.ServiceUnavailable("Timeout", dummyReq, null, Collections.emptyMap()))
                .when(inventarioClient).descontarStockBulk(any());

        VentaRequest request = VentaRequest.builder()
                .clienteRut("44444444-4")
                .clienteNombre("Andrea Cliente")
                .items(List.of(DetalleVentaRequest.builder().codigoPastel("PAS-001").cantidad(1).build()))
                .build();

        assertThrows(ResponseStatusException.class, () -> ventaService.crearVenta(request, "ONLINE"));

        verify(catalogoClient, times(1)).obtenerPorCodigosBulk(List.of("PAS-001"));
        verify(catalogoClient, never()).obtenerPorCodigo(any());
        verify(ventaRepository, times(1)).deleteById(77L);
        verifyNoInteractions(sqsEventPublisher);
    }
}
