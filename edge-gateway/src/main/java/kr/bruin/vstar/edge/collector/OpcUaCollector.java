package kr.bruin.vstar.edge.collector;

import kr.bruin.vstar.edge.TagCatalog;
import kr.bruin.vstar.edge.TagCatalog.TagDefinition;
import kr.bruin.vstar.edge.TagCatalog.UpdateMode;
import kr.bruin.vstar.edge.buffer.LocalSpillBuffer;
import kr.bruin.vstar.edge.publisher.TagPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.api.subscriptions.UaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.api.subscriptions.UaSubscription;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.*;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Slf4j
@Component
@RequiredArgsConstructor
public class OpcUaCollector {
    
    private final OpcUaClient opcUaClient;
    private final TagPublisher tagPublisher;
    private final LocalSpillBuffer spillBuffer;
    
    private final Map<String, Object> latestValues = new ConcurrentHashMap<>();
    private final Map<String, Object> unitSnapshot = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newFixedThreadPool(4);
    
    private volatile String currentUnitId = null;
    private volatile boolean indexDoneTriggered = false;
    private UaSubscription subscription;
    
    @PostConstruct
    public void initialize() {
        try {
            opcUaClient.connect().get();
            setupSubscriptions();
            log.info("OPC UA Collector initialized and connected");
        } catch (Exception e) {
            log.error("Failed to initialize OPC UA connection", e);
            spillBuffer.setOfflineMode(true);
        }
    }
    
    private void setupSubscriptions() throws Exception {
        subscription = opcUaClient.getSubscriptionManager()
            .createSubscription(250.0).get();
        
        // Subscribe to critical tags
        List<TagDefinition> subscribeTags = TagCatalog.getTagsByMode(UpdateMode.SUBSCRIBE);
        List<MonitoredItemCreateRequest> requests = new ArrayList<>();
        
        for (TagDefinition tag : subscribeTags) {
            ReadValueId readValueId = new ReadValueId(
                NodeId.parse(tag.getNodeId()),
                AttributeId.Value.uid(),
                null,
                QualifiedName.NULL_VALUE
            );
            
            MonitoringParameters parameters = new MonitoringParameters(
                UInteger.valueOf(requests.size() + 1),
                250.0,
                null,
                UInteger.valueOf(20),
                true
            );
            
            requests.add(new MonitoredItemCreateRequest(
                readValueId,
                MonitoringMode.Reporting,
                parameters
            ));
        }
        
        List<UaMonitoredItem> items = subscription.createMonitoredItems(
            TimestampsToReturn.Both,
            requests,
            (item, id) -> item.setValueConsumer(this::onSubscriptionValue)
        ).get();
        
        log.info("Created {} monitored items", items.size());
        
        // Special handling for IndexDoneTrigger
        setupIndexDoneTrigger();
    }
    
    private void setupIndexDoneTrigger() {
        TagDefinition indexTag = TagCatalog.getTag("LINE.IndexDoneTrigger");
        if (indexTag != null) {
            try {
                ReadValueId readValueId = new ReadValueId(
                    NodeId.parse(indexTag.getNodeId()),
                    AttributeId.Value.uid(),
                    null,
                    QualifiedName.NULL_VALUE
                );
                
                MonitoringParameters parameters = new MonitoringParameters(
                    UInteger.valueOf(9999),
                    50.0,
                    null,
                    UInteger.valueOf(1),
                    true
                );
                
                MonitoredItemCreateRequest request = new MonitoredItemCreateRequest(
                    readValueId,
                    MonitoringMode.Reporting,
                    parameters
                );
                
                subscription.createMonitoredItems(
                    TimestampsToReturn.Both,
                    List.of(request),
                    (item, id) -> item.setValueConsumer(dataValue -> {
                        if (dataValue.getValue().getValue() != null) {
                            boolean triggered = (boolean) dataValue.getValue().getValue();
                            if (triggered && !indexDoneTriggered) {
                                onIndexDone();
                            }
                            indexDoneTriggered = triggered;
                        }
                    })
                ).get();
            } catch (Exception e) {
                log.error("Failed to setup index trigger monitoring", e);
            }
        }
    }
    
    private void onSubscriptionValue(DataValue value) {
        // Process subscription values
        if (value.getValue() != null && value.getValue().getValue() != null) {
            String tagName = identifyTag(value);
            if (tagName != null) {
                latestValues.put(tagName, value.getValue().getValue());
                
                // Check for current unit ID update
                if ("UNIT.CurrentId".equals(tagName)) {
                    currentUnitId = value.getValue().getValue().toString();
                }
            }
        }
    }
    
    private String identifyTag(DataValue value) {
        // In real implementation, map DataValue back to tag name
        // This is simplified
        return null;
    }
    
    private void onIndexDone() {
        log.info("Index done triggered for unit: {}", currentUnitId);
        
        // Capture unit-triggered values
        CompletableFuture.runAsync(() -> {
            try {
                captureUnitSnapshot();
                processUnitData();
            } catch (Exception e) {
                log.error("Failed to process index done event", e);
            }
        }, executor);
    }
    
    private void captureUnitSnapshot() throws Exception {
        List<TagDefinition> unitTags = TagCatalog.getTagsByMode(UpdateMode.UNIT_TRIGGERED);
        List<NodeId> nodeIds = unitTags.stream()
            .map(tag -> NodeId.parse(tag.getNodeId()))
            .toList();
        
        List<DataValue> values = opcUaClient.read(
            0.0,
            TimestampsToReturn.Both,
            nodeIds,
            AttributeId.Value.uid()
        ).get();
        
        unitSnapshot.clear();
        for (int i = 0; i < unitTags.size(); i++) {
            TagDefinition tag = unitTags.get(i);
            DataValue value = values.get(i);
            if (value.getValue() != null && value.getValue().getValue() != null) {
                unitSnapshot.put(tag.getDisplayName(), value.getValue().getValue());
            }
        }
        
        unitSnapshot.put("unit_id", currentUnitId);
        unitSnapshot.put("timestamp", Instant.now().toString());
    }
    
    private void processUnitData() {
        Map<String, Object> data = new HashMap<>(unitSnapshot);
        data.put("type", "unit_snapshot");
        
        // Calculate derived values
        calculatePlasmaToDispenseTime(data);
        
        // Publish or buffer
        boolean published = tagPublisher.publishUnitSnapshot(data);
        if (!published) {
            spillBuffer.write(data);
        }
    }
    
    private void calculatePlasmaToDispenseTime(Map<String, Object> data) {
        String exitTime = (String) data.get("ST04 Exit Timestamp");
        String entryTime = (String) data.get("ST05 Entry Timestamp");
        
        if (exitTime != null && entryTime != null) {
            try {
                Instant exit = Instant.parse(exitTime);
                Instant entry = Instant.parse(entryTime);
                long millis = entry.toEpochMilli() - exit.toEpochMilli();
                data.put("plasma_to_dispense_ms", millis);
            } catch (Exception e) {
                log.warn("Failed to calculate plasma to dispense time", e);
            }
        }
    }
    
    @Scheduled(fixedDelay = 1000)
    public void pollRegularTags() {
        Map<Integer, List<TagDefinition>> tagsByInterval = new HashMap<>();
        
        for (TagDefinition tag : TagCatalog.getTagsByMode(UpdateMode.POLL)) {
            tagsByInterval.computeIfAbsent(tag.getPollIntervalMs(), k -> new ArrayList<>()).add(tag);
        }
        
        long now = System.currentTimeMillis();
        for (Map.Entry<Integer, List<TagDefinition>> entry : tagsByInterval.entrySet()) {
            if (now % entry.getKey() < 1000) {
                pollTags(entry.getValue());
            }
        }
    }
    
    private void pollTags(List<TagDefinition> tags) {
        CompletableFuture.runAsync(() -> {
            try {
                List<NodeId> nodeIds = tags.stream()
                    .map(tag -> NodeId.parse(tag.getNodeId()))
                    .toList();
                
                List<DataValue> values = opcUaClient.read(
                    0.0,
                    TimestampsToReturn.Both,
                    nodeIds,
                    AttributeId.Value.uid()
                ).get();
                
                Map<String, Object> pollData = new HashMap<>();
                pollData.put("type", "poll_data");
                pollData.put("timestamp", Instant.now().toString());
                
                for (int i = 0; i < tags.size(); i++) {
                    TagDefinition tag = tags.get(i);
                    DataValue value = values.get(i);
                    if (value.getValue() != null && value.getValue().getValue() != null) {
                        pollData.put(tag.getDisplayName(), value.getValue().getValue());
                        latestValues.put(tag.getDisplayName(), value.getValue().getValue());
                    }
                }
                
                tagPublisher.publishPollData(pollData);
                
            } catch (Exception e) {
                log.error("Failed to poll tags", e);
            }
        }, executor);
    }
    
    @Scheduled(fixedDelay = 30000)
    public void drainSpillBuffer() {
        if (spillBuffer.hasData()) {
            List<Map<String, Object>> buffered = spillBuffer.drain(100);
            for (Map<String, Object> data : buffered) {
                String type = (String) data.get("type");
                if ("unit_snapshot".equals(type)) {
                    tagPublisher.publishUnitSnapshot(data);
                } else {
                    tagPublisher.publishPollData(data);
                }
            }
        }
    }
    
    @PreDestroy
    public void shutdown() {
        try {
            if (subscription != null) {
                subscription.delete();
            }
            opcUaClient.disconnect().get();
            executor.shutdown();
        } catch (Exception e) {
            log.error("Error during shutdown", e);
        }
    }
}