-- Ventas iniciales y su detalle
INSERT INTO venta (id, fecha_venta, cliente_rut, cliente_nombre, vendedor_rut, total_venta, estado_venta, notas)
SELECT 1, NOW(), '44444444-4', 'Andrea Cliente', '22222222-2', 32400.00, 'PAGADA', 'Venta mostrador pagada'
WHERE NOT EXISTS (SELECT 1 FROM venta WHERE id = 1);

INSERT INTO detalle_venta (venta_id, codigo_pastel, nombre_pastel, cantidad, precio_unitario, subtotal)
SELECT 1, 'PAS-001', 'Torta Tres Leches', 1, 18900.00, 18900.00
WHERE NOT EXISTS (SELECT 1 FROM detalle_venta WHERE venta_id = 1 AND codigo_pastel = 'PAS-001');

INSERT INTO detalle_venta (venta_id, codigo_pastel, nombre_pastel, cantidad, precio_unitario, subtotal)
SELECT 1, 'PAS-002', 'Kuchen de Frambuesa', 1, 13500.00, 13500.00
WHERE NOT EXISTS (SELECT 1 FROM detalle_venta WHERE venta_id = 1 AND codigo_pastel = 'PAS-002');

INSERT INTO venta (id, fecha_venta, cliente_rut, cliente_nombre, vendedor_rut, total_venta, estado_venta, notas)
SELECT 2, NOW(), '44444444-4', 'Andrea Cliente', '11111111-1', 16500.00, 'PENDIENTE_PAGO', 'Reserva para retiro en tienda'
WHERE NOT EXISTS (SELECT 1 FROM venta WHERE id = 2);

INSERT INTO detalle_venta (venta_id, codigo_pastel, nombre_pastel, cantidad, precio_unitario, subtotal)
SELECT 2, 'PAS-004', 'Cheesecake de Maracuyá', 1, 16500.00, 16500.00
WHERE NOT EXISTS (SELECT 1 FROM detalle_venta WHERE venta_id = 2 AND codigo_pastel = 'PAS-004');
