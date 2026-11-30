package org.gestionpastelera.ms_venta.event;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EventoPasteleria {
    private String eventId;
    private String eventType;
    private String sourceService;
    private String timestamp;
    private Map<String, Object> payload;
}
