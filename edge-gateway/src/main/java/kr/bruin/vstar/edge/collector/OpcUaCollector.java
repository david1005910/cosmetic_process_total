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

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@RequiredArgsConstructor
public class OpcUaCollector {
    
    /**
     * Sampling interval for LINE.IndexDoneTrigger, in milliseconds.
     *
     * Must stay well below the PLC's guaranteed pulse width; a missed rising
     * edge means a unit is never snapshotted and has no genealogy.
     */
    private static final double INDEX_TRIGGER_SAMPLING_MS = 20.0;

    /**
     * Ceiling on any single OPC UA read, in milliseconds.
     *
     * Well under one takt (5.4 s): a read that has not returned by then has
     * already missed its unit, and holding the thread only costs the next one
     * too.
     */
    private static final long READ_TIMEOUT_MS = 3000;

    /** Catalog key of the pulse that defines a unit boundary. */
    private static final String INDEX_DONE_TAG = "LINE.IndexDoneTrigger";

    /** Catalog key carrying the identity of the cartridge currently at the line. */
    private static final String UNIT_ID_TAG = "UNIT.CurrentId";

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

            // The index trigger is a short pulse, not a level: it has to be
            // sampled well inside the PLC's guaranteed hold time or the rising
            // edge is simply never observed — and a missed edge means that unit
            // is never snapshotted. Everything else is a level and 250 ms is
            // ample.
            boolean isIndexTrigger = INDEX_DONE_TAG.equals(tagKeyOf(tag));
            double samplingMs = isIndexTrigger ? INDEX_TRIGGER_SAMPLING_MS : 250.0;

            MonitoringParameters parameters = new MonitoringParameters(
                UInteger.valueOf(requests.size() + 1),
                samplingMs,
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
        
        // The tag a value belongs to cannot be recovered from the DataValue
        // itself — it carries no node identity. The association has to be made
        // here, at creation time, where the request index still lines up with
        // the tag list, and captured in each item's own consumer.
        List<String> tagKeys = subscribeTags.stream().map(this::tagKeyOf).toList();

        List<UaMonitoredItem> items = subscription.createMonitoredItems(
            TimestampsToReturn.Both,
            requests,
            (item, index) -> {
                String tagKey = (index >= 0 && index < tagKeys.size()) ? tagKeys.get(index) : null;
                item.setValueConsumer(value -> onTagValue(tagKey, value));
            }
        ).get();

        // Per-item status, not just the count. A subscription can be created
        // successfully while individual items are rejected, and the symptom of
        // that is silence — no values, no error. Silence is indistinguishable
        // from "the line is idle", so the status has to be stated at startup.
        for (int i = 0; i < items.size(); i++) {
            UaMonitoredItem item = items.get(i);
            String key = i < tagKeys.size() ? tagKeys.get(i) : "?";
            if (item.getStatusCode().isGood()) {
                log.info("Monitoring {} (revised sampling {} ms)", key, item.getRevisedSamplingInterval());
            } else {
                log.error("Monitored item REJECTED for {}: {}", key, item.getStatusCode());
            }
        }
    }
    
    /**
     * Handles one subscribed tag update.
     *
     * UNIT.CurrentId is the load-bearing one: it is what stamps a unit id onto
     * every snapshot, and without it MES Core cannot attribute a measurement to
     * a cartridge at all. A blank value is ignored rather than latched, so a
     * momentary empty read does not orphan the units that follow it.
     */
    private void onTagValue(String tagKey, DataValue value) {
        if (tagKey == null || value == null
            || value.getValue() == null || value.getValue().getValue() == null) {
            return;
        }

        Object raw = value.getValue().getValue();
        latestValues.put(tagKey, raw);

        if (UNIT_ID_TAG.equals(tagKey)) {
            String unitId = raw.toString().trim();
            if (!unitId.isEmpty()) {
                currentUnitId = unitId;
            }
            return;
        }

        if (INDEX_DONE_TAG.equals(tagKey) && raw instanceof Boolean triggered) {
            // Rising edge only. The PLC holds the pulse high for a short window
            // and then drops it; acting on the falling edge too would snapshot
            // the same unit twice.
            if (triggered && !indexDoneTriggered) {
                onIndexDone();
            }
            indexDoneTriggered = triggered;
        }
    }

    /** "ns=2;s=UNIT.CurrentId" -&gt; "UNIT.CurrentId". */
    private String tagKeyOf(TagDefinition tag) {
        String nodeId = tag.getNodeId();
        int marker = nodeId.indexOf(";s=");
        return marker >= 0 ? nodeId.substring(marker + 3) : nodeId;
    }


    private void onIndexDone() {
        log.info("Index done triggered for unit: {}", currentUnitId);
        
        // Capture unit-triggered values
        CompletableFuture.runAsync(() -> {
            try {
                processUnitData(captureUnitSnapshot());
            } catch (Exception e) {
                log.error("Failed to process index done event", e);
            }
        }, executor);
    }
    
    private Map<String, Object> captureUnitSnapshot() throws Exception {
        List<TagDefinition> unitTags = TagCatalog.getTagsByMode(UpdateMode.UNIT_TRIGGERED);
        List<NodeId> nodeIds = unitTags.stream()
            .map(tag -> NodeId.parse(tag.getNodeId()))
            .toList();
        
        // Bounded wait. An unbounded get() here is how collection dies silently:
        // the snapshot tasks run on a fixed pool, and if reads stop completing
        // every thread parks forever, so no later index pulse is ever serviced.
        // The symptom is a gateway that looks healthy and produces nothing.
        List<DataValue> values = opcUaClient.readValues(
            0.0,
            TimestampsToReturn.Both,
            nodeIds
        ).get(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);

        // Built locally and returned, never accumulated in shared state. Two
        // index pulses can overlap on the executor, and a shared map cleared at
        // the top of this method would let one unit's values leak into
        // another's snapshot — attribution would be silently wrong, which is
        // precisely the failure the index-triggered design exists to prevent.
        Map<String, Object> snapshot = new LinkedHashMap<>();
        for (int i = 0; i < unitTags.size(); i++) {
            TagDefinition tag = unitTags.get(i);
            DataValue value = values.get(i);
            if (value.getValue() != null && value.getValue().getValue() != null) {
                snapshot.put(tag.getDisplayName(), value.getValue().getValue());
            }
        }

        snapshot.put("unit_id", currentUnitId);
        snapshot.put("timestamp", Instant.now().toString());
        return snapshot;
    }
    
    private void processUnitData(Map<String, Object> snapshot) {
        Map<String, Object> data = new LinkedHashMap<>(snapshot);
        data.put("type", "unit_snapshot");

        // Calculate derived values
        calculatePlasmaToDispenseTime(data);

        // A snapshot with no unit id cannot be attributed to a cartridge, and
        // MES Core will drop it on arrival. Spill it instead of publishing into
        // the void, so nothing is lost while the cause is investigated.
        if (data.get("unit_id") == null) {
            log.warn("Unit snapshot has no unit id — spilling rather than publishing an unattributable record");
            spillBuffer.write(data);
            return;
        }

        // Publish or buffer. Principle II lives on this branch: whatever fails
        // upstream, the measurement must survive on local disk.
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
                
                List<DataValue> values = opcUaClient.readValues(
                    0.0,
                    TimestampsToReturn.Both,
                    nodeIds
                ).get(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);

                Map<String, Object> pollData = new LinkedHashMap<>();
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
    
    /**
     * Push spilled measurements back once the broker is reachable again.
     *
     * A record is only removed from disk after its republish succeeded. Deleting
     * on read would turn a still-down broker into permanent data loss, which is
     * the exact opposite of what the buffer is for. Redelivery is harmless: MES
     * Core is idempotent per (unit_id, station), so retrying at record
     * granularity is safe and needs no offset bookkeeping.
     */
    @Scheduled(fixedDelay = 30000)
    public void drainSpillBuffer() {
        if (!spillBuffer.hasData()) {
            return;
        }

        int republished = spillBuffer.drain(100, data -> {
            String type = (String) data.get("type");
            return "unit_snapshot".equals(type)
                ? tagPublisher.publishUnitSnapshot(data)
                : tagPublisher.publishPollData(data);
        });

        if (republished > 0) {
            log.info("Republished {} spilled record(s)", republished);
        }
    }
    
    @PreDestroy
    public void shutdown() {
        try {
            if (subscription != null) {
                // UaSubscription has no delete() in Milo 0.6.x — deletion is a
                // subscription-manager operation keyed by id.
                opcUaClient.getSubscriptionManager()
                    .deleteSubscription(subscription.getSubscriptionId())
                    .get();
            }
            opcUaClient.disconnect().get();
            executor.shutdown();
        } catch (Exception e) {
            log.error("Error during shutdown", e);
        }
    }
}