package org.gestionpastelera.ms_venta.dto.request;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.*;

import java.math.BigDecimal;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class DetalleVentaRequest {

    @NotBlank(message = "El código del pastel es obligatorio")
    @Size(max = 30, message = "El código del pastel no puede superar los 30 caracteres")
    private String codigoPastel;

    @Size(max = 120, message = "El nombre del pastel no puede superar los 120 caracteres")
    private String nombrePastel;

    @NotNull(message = "La cantidad es obligatoria")
    @Min(value = 1, message = "La cantidad debe ser mayor o igual a 1")
    private Integer cantidad;

    @DecimalMin(value = "0.01", message = "El precio unitario debe ser mayor a 0")
    @Digits(integer = 10, fraction = 2, message = "El precio unitario debe tener hasta 10 dígitos enteros y 2 decimales")
    private BigDecimal precioUnitario;
}
