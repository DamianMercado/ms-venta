package org.gestionpastelera.ms_venta.client;

import org.gestionpastelera.ms_venta.client.dto.PastelClientResponse;
import org.gestionpastelera.ms_venta.config.FeignConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

@FeignClient(name = "ms-catalogo", url = "${services.catalogo.url}", configuration = FeignConfig.class)
public interface CatalogoClient {

    @GetMapping("/api/v1/catalogo/codigo/{codigoPastel}")
    PastelClientResponse obtenerPorCodigo(@PathVariable("codigoPastel") String codigoPastel);
}
