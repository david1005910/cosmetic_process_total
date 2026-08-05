package kr.bruin.vstar.edge.publisher;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

@Slf4j
@Component
@RequiredArgsConstructor
public class TagPublisher {
    
    private final KafkaTemplate<String, Map<String, Object>> kafkaTemplate;
    
    private static final String TOPIC_UNIT_SNAPSHOT = "vstar.unit.snapshot";
    private static final String TOPIC_TAG_SAMPLES = "vstar.tag.samples";
    private static final String TOPIC_EVENTS = "vstar.events";
    private static final String TOPIC_ALARMS = "vstar.alarms";
    
    public boolean publishUnitSnapshot(Map<String, Object> snapshot) {
        try {
            String unitId = (String) snapshot.get("unit_id");
            CompletableFuture<SendResult<String, Map<String, Object>>> future = 
                kafkaTemplate.send(TOPIC_UNIT_SNAPSHOT, unitId, snapshot);
            
            future.whenComplete((result, ex) -> {
                if (ex == null) {
                    log.debug("Published unit snapshot for: {}", unitId);
                } else {
                    log.error("Failed to publish unit snapshot", ex);
                }
            });
            
            return true;
        } catch (Exception e) {
            log.error("Error publishing unit snapshot", e);
            return false;
        }
    }
    
    public boolean publishPollData(Map<String, Object> data) {
        try {
            CompletableFuture<SendResult<String, Map<String, Object>>> future = 
                kafkaTemplate.send(TOPIC_TAG_SAMPLES, data);
            
            future.whenComplete((result, ex) -> {
                if (ex == null) {
                    log.debug("Published poll data");
                } else {
                    log.error("Failed to publish poll data", ex);
                }
            });
            
            return true;
        } catch (Exception e) {
            log.error("Error publishing poll data", e);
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