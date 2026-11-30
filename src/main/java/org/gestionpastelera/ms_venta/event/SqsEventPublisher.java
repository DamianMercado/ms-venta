package org.gestionpastelera.ms_venta.event;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Component
@Slf4j
public class SqsEventPublisher {

    private static final String SOURCE_SERVICE = "ms-venta";

    private final ObjectProvider<SqsClient> sqsClientProvider;
    private final ObjectMapper objectMapper;
    private final boolean sqsEnabled;
    private final String queueUrl;

    public SqsEventPublisher(
            ObjectProvider<SqsClient> sqsClientProvider,
            ObjectMapper objectMapper,
            @Value("${aws.sqs.enabled:false}") boolean sqsEnabled,
            @Value("${aws.sqs.queue-url:}") String queueUrl
    ) {
        this.sqsClientProvider = sqsClientProvider;
        this.objectMapper = objectMapper;
        this.sqsEnabled = sqsEnabled;
        this.queueUrl = queueUrl;
    }

    public void publicarEvento(String eventType, Map<String, Object> payload) {
        if (!sqsEnabled || queueUrl == null || queueUrl.isBlank()) {
            log.debug("SQS deshabilitado o sin queueUrl; omitiendo evento {}", eventType);
            return;
        }

        EventoPasteleria evento = EventoPasteleria.builder()
                .eventId(UUID.randomUUID().toString())
                .eventType(eventType)
                .sourceService(SOURCE_SERVICE)
                .timestamp(Instant.now().toString())
                .payload(payload)
                .build();

        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    enviarAhora(evento);
                }
            });
        } else {
            enviarAhora(evento);
        }
    }

    private void enviarAhora(EventoPasteleria evento) {
        SqsClient sqsClient = sqsClientProvider.getIfAvailable();
        if (sqsClient == null) {
            log.warn("SqsClient no disponible para publicar evento {}", evento.getEventType());
            return;
        }

        try {
            String body = objectMapper.writeValueAsString(evento);
            SendMessageRequest request = SendMessageRequest.builder()
                    .queueUrl(queueUrl)
                    .messageBody(body)
                    .messageAttributes(Map.of(
                            "eventType", MessageAttributeValue.builder()
                                    .dataType("String")
                                    .stringValue(evento.getEventType())
                                    .build(),
                            "sourceService", MessageAttributeValue.builder()
                                    .dataType("String")
                                    .stringValue(SOURCE_SERVICE)
                                    .build()
                    ))
                    .build();

            SendMessageResponse response = sqsClient.sendMessage(request);
            log.info("Evento {} publicado en SQS (eventId={}, messageId={})",
                    evento.getEventType(), evento.getEventId(), response.messageId());
        } catch (Exception e) {
            log.error("No se pudo publicar el evento {} (eventId={}) en SQS: {}",
                    evento.getEventType(), evento.getEventId(), e.getMessage(), e);
        }
    }
}
