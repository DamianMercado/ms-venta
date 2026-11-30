package org.gestionpastelera.ms_venta.client;

import org.gestionpastelera.ms_venta.client.dto.PastelClientResponse;
import org.gestionpastelera.ms_venta.config.FeignConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

import java.util.List;

@FeignClient(name = "ms-catalogo", url = "${services.catalogo.url}", configuration = FeignConfig.class)
public interface CatalogoClient {

    @GetMapping("/api/v1/catalogo/codigo/{codigoPastel}")
    PastelClientResponse obtenerPorCodigo(@PathVariable("codigoPastel") String codigoPastel);

    @PostMapping("/api/v1/catalogo/codigos/bulk")
    List<PastelClientResponse> obtenerPorCodigosBulk(@RequestBody List<String> codigos);
}
