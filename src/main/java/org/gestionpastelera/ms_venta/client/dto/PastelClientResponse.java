package org.gestionpastelera.ms_venta.client.dto;

import lombok.*;

import java.math.BigDecimal;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PastelClientResponse {

    private Long id;
    private String codigoPastel;
    private String nombre;
    private BigDecimal precioVenta;
    private Boolean activo;
}
