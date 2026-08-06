package kr.bruin.vstar.edge.publisher;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Slf4j
@Component
@RequiredArgsConstructor
public class TagPublisher {
    
    private final KafkaTemplate<String, Map<String, Object>> kafkaTemplate;
    
    private static final String TOPIC_UNIT_SNAPSHOT = "vstar.unit.snapshot";
    private static final String TOPIC_TAG_SAMPLES = "vstar.tag.samples";
    private static final String TOPIC_EVENTS = "vstar.events";
    private static final String TOPIC_ALARMS = "vstar.alarms";
    
    /**
     * How long to wait for a broker acknowledgement before treating the send as
     * failed and letting the caller spill it.
     *
     * Bounded deliberately: the collector must not stall behind an unreachable
     * broker, because the equipment keeps indexing regardless. One takt is
     * 5.4 s, so a few seconds is the whole budget.
     */
    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(5);

    /**
     * Publishes a unit snapshot and reports whether the broker actually took it.
     *
     * The return value has to reflect the real outcome, not merely that a send
     * was queued. The caller spills to local disk when this returns false, and
     * that fallback is the physical implementation of Principle II — equipment
     * availability first, measurements survive an upstream outage. A method that
     * always returned true would make the spill buffer unreachable and quietly
     * discard every measurement taken while Kafka was down.
     */
    public boolean publishUnitSnapshot(Map<String, Object> snapshot) {
        String unitId = (String) snapshot.get("unit_id");
        return send(TOPIC_UNIT_SNAPSHOT, unitId, snapshot, "unit snapshot " + unitId);
    }

    public boolean publishPollData(Map<String, Object> data) {
        return send(TOPIC_TAG_SAMPLES, null, data, "poll data");
    }

    private boolean send(String topic, String key, Map<String, Object> payload, String description) {
        try {
            CompletableFuture<SendResult<String, Map<String, Object>>> future =
                key == null
                    ? kafkaTemplate.send(topic, payload)
                    : kafkaTemplate.send(topic, key, payload);

            future.get(SEND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            log.debug("Published {} to {}", description, topic);
            return true;

        } catch (TimeoutException e) {
            log.warn("Timed out publishing {} to {} after {}s — will spill",
                description, topic, SEND_TIMEOUT.toSeconds());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted publishing {} to {} — will spill", description, topic);
            return false;
        } catch (Exception e) {
            log.warn("Failed to publish {} to {} ({}) — will spill",
                description, topic, e.getMessage());
            return false;
        }
    }
    
    public boolean publishEvent(String eventType, Map<String, Object> eventData) {
        try {
            eventData.put("event_type", eventType);
            eventData.put("timestamp", System.currentTimeMillis());
            
            kafkaTemplate.send(TOPIC_EVENTS, eventType, eventData);
            log.info("Published event: {}", eventType);
            return true;
        } catch (Exception e) {
            log.error("Error publishing event", e);
            return false;
        }
    }
    
    public boolean publishAlarm(String alarmCode, String severity, String message) {
        try {
            Map<String, Object> alarm = Map.of(
                "code", alarmCode,
                "severity", severity,
                "message", message,
                "timestamp", System.currentTimeMillis()
            );
            
            kafkaTemplate.send(TOPIC_ALARMS, alarmCode, alarm);
            log.warn("Published alarm: {} - {}", alarmCode, message);
            return true;
        } catch (Exception e) {
            log.error("Error publishing alarm", e);
            return false;
        }
    }
}