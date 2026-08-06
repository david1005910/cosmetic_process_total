package kr.bruin.vstar.edge;

import java.util.*;
import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
public class TagCatalog {
    
    public enum TagType { 
        ANALOG, DIGITAL, STRING, WAVEFORM 
    }
    
    public enum UpdateMode { 
        POLL, SUBSCRIBE, UNIT_TRIGGERED 
    }
    
    @AllArgsConstructor
    @Getter
    public static class TagDefinition {
        private final String nodeId;
        private final String displayName;
        private final TagType type;
        private final UpdateMode mode;
        private final int pollIntervalMs;
        private final String unit;
        private final boolean critical;
    }
    
    private static final Map<String, TagDefinition> TAGS = new LinkedHashMap<>();
    
    static {
        // Line-level tags
        TAGS.put("LINE.IndexDoneTrigger", new TagDefinition(
            "ns=2;s=LINE.IndexDoneTrigger",
            "Index Complete Trigger",
            TagType.DIGITAL,
            UpdateMode.SUBSCRIBE,
            0,
            "boolean",
            true
        ));
        
        TAGS.put("LINE.CurrentTactMs", new TagDefinition(
            "ns=2;s=LINE.CurrentTactMs",
            "Current Tact Time",
            TagType.ANALOG,
            UpdateMode.POLL,
            1000,
            "ms",
            false
        ));
        
        TAGS.put("LINE.UnitsProduced", new TagDefinition(
            "ns=2;s=LINE.UnitsProduced",
            "Total Units Produced",
            TagType.ANALOG,
            UpdateMode.POLL,
            5000,
            "count",
            false
        ));
        
        // ST01 - Loading
        TAGS.put("ST01.UnitPresent", new TagDefinition(
            "ns=2;s=ST01.UnitPresent",
            "ST01 Unit Present",
            TagType.DIGITAL,
            UpdateMode.UNIT_TRIGGERED,
            0,
            "boolean",
            false
        ));
        
        // ST02 - Body/Vessel Insert
        TAGS.put("ST02.InsertForce", new TagDefinition(
            "ns=2;s=ST02.InsertForce",
            "ST02 Insert Force",
            TagType.ANALOG,
            UpdateMode.UNIT_TRIGGERED,
            0,
            "N",
            true
        ));
        
        TAGS.put("ST02.CurveBuffer", new TagDefinition(
            "ns=2;s=ST02.CurveBuffer",
            "ST02 Force Curve",
            TagType.WAVEFORM,
            UpdateMode.UNIT_TRIGGERED,
            0,
            "N[]",
            true
        ));
        
        // ST03 - Cap Supply
        TAGS.put("ST03.CapPresent", new TagDefinition(
            "ns=2;s=ST03.CapPresent",
            "ST03 Cap Present",
            TagType.DIGITAL,
            UpdateMode.UNIT_TRIGGERED,
            0,
            "boolean",
            false
        ));
        
        TAGS.put("ST03.Feeder1FeedRate", new TagDefinition(
            "ns=2;s=ST03.Feeder1FeedRate",
            "Feeder 1 Feed Rate",
            TagType.ANALOG,
            UpdateMode.POLL,
            5000,
            "%",
            false
        ));
        
        TAGS.put("ST03.Feeder2FeedRate", new TagDefinition(
            "ns=2;s=ST03.Feeder2FeedRate",
            "Feeder 2 Feed Rate",
            TagType.ANALOG,
            UpdateMode.POLL,
            5000,
            "%",
            false
        ));
        
        TAGS.put("ST03.Feeder3FeedRate", new TagDefinition(
            "ns=2;s=ST03.Feeder3FeedRate",
            "Feeder 3 Feed Rate",
            TagType.ANALOG,
            UpdateMode.POLL,
            5000,
            "%",
            true
        ));
        
        // ST04 - Plasma Treatment
        TAGS.put("ST04.PlasmaPower", new TagDefinition(
            "ns=2;s=ST04.PlasmaPower",
            "ST04 Plasma Power",
            TagType.ANALOG,
            UpdateMode.UNIT_TRIGGERED,
            0,
            "W",
            true
        ));
        
        TAGS.put("ST04.PlasmaDuration", new TagDefinition(
            "ns=2;s=ST04.PlasmaDuration",
            "ST04 Plasma Duration",
            TagType.ANALOG,
            UpdateMode.UNIT_TRIGGERED,
            0,
            "ms",
            true
        ));
        
        TAGS.put("ST04.ExitTimestamp", new TagDefinition(
            "ns=2;s=ST04.ExitTimestamp",
            "ST04 Exit Timestamp",
            TagType.STRING,
            UpdateMode.UNIT_TRIGGERED,
            0,
            "ISO8601",
            true
        ));
        
        // ST05 - Dispense
        TAGS.put("ST05.EntryTimestamp", new TagDefinition(
            "ns=2;s=ST05.EntryTimestamp",
            "ST05 Entry Timestamp",
            TagType.STRING,
            UpdateMode.UNIT_TRIGGERED,
            0,
            "ISO8601",
            true
        ));

        // Which of the five lanes the indexed unit is on. Only the PLC knows:
        // all five nozzles fire on every index, so the volumes cannot reveal it.
        // Without this tag the upper software has to guess, every measurement
        // lands on one channel, and per-channel control charts become
        // meaningless. Critical for principle VI.
        TAGS.put("ST05.ActiveChannel", new TagDefinition(
            "ns=2;s=ST05.ActiveChannel",
            "ST05 Active Channel",
            TagType.ANALOG,
            UpdateMode.UNIT_TRIGGERED,
            0,
            "channel",
            true
        ));
        
        for (int ch = 1; ch <= 5; ch++) {
            TAGS.put("ST05.Ch" + ch + ".PumpVolume", new TagDefinition(
                "ns=2;s=ST05.Ch" + ch + ".PumpVolume",
                "ST05 Channel " + ch + " Pump Volume",
                TagType.ANALOG,
                UpdateMode.UNIT_TRIGGERED,
                0,
                "mL",
                true
            ));
            
            TAGS.put("ST05.Ch" + ch + ".VisionVolume", new TagDefinition(
                "ns=2;s=ST05.Ch" + ch + ".VisionVolume",
                "ST05 Channel " + ch + " Vision Volume",
                TagType.ANALOG,
                UpdateMode.UNIT_TRIGGERED,
                0,
                "mL",
                false
            ));
        }
        
        TAGS.put("ST05.SolutionTemp", new TagDefinition(
            "ns=2;s=ST05.SolutionTemp",
            "ST05 Solution Temperature",
            TagType.ANALOG,
            UpdateMode.POLL,
            30000,
            "°C",
            false
        ));
        
        // ST06 - Capping
        TAGS.put("ST06.CappingTorque", new TagDefinition(
            "ns=2;s=ST06.CappingTorque",
            "ST06 Capping Torque",
            TagType.ANALOG,
            UpdateMode.UNIT_TRIGGERED,
            0,
            "Nm",
            false
        ));
        
        TAGS.put("ST06.CappingResult", new TagDefinition(
            "ns=2;s=ST06.CappingResult",
            "ST06 Capping Result",
            TagType.DIGITAL,
            UpdateMode.UNIT_TRIGGERED,
            0,
            "boolean",
            false
        ));
        
        // ST07 - Final Inspection
        TAGS.put("ST07.VisionResult", new TagDefinition(
            "ns=2;s=ST07.VisionResult",
            "ST07 Vision Result",
            TagType.DIGITAL,
            UpdateMode.UNIT_TRIGGERED,
            0,
            "boolean",
            false
        ));
        
        TAGS.put("ST07.RejectCode", new TagDefinition(
            "ns=2;s=ST07.RejectCode",
            "ST07 Reject Code",
            TagType.STRING,
            UpdateMode.UNIT_TRIGGERED,
            0,
            "code",
            false
        ));
        
        // Unit tracking
        TAGS.put("UNIT.CurrentId", new TagDefinition(
            "ns=2;s=UNIT.CurrentId",
            "Current Unit ID",
            TagType.STRING,
            UpdateMode.SUBSCRIBE,
            0,
            "id",
            true
        ));
        
        TAGS.put("UNIT.ShiftRegister", new TagDefinition(
            "ns=2;s=UNIT.ShiftRegister",
            "Unit Shift Register",
            TagType.STRING,
            UpdateMode.POLL,
            1000,
            "csv",
            false
        ));
    }
    
    public static Map<String, TagDefinition> getAllTags() {
        return Collections.unmodifiableMap(TAGS);
    }
    
    public static TagDefinition getTag(String name) {
        return TAGS.get(name);
    }
    
    public static List<TagDefinition> getTagsByMode(UpdateMode mode) {
        return TAGS.values().stream()
            .filter(tag -> tag.getMode() == mode)
            .toList();
    }
    
    public static List<TagDefinition> getCriticalTags() {
        return TAGS.values().stream()
            .filter(TagDefinition::isCritical)
            .toList();
    }
    
    public static String toInterfaceSpec() {
        StringBuilder sb = new StringBuilder();
        sb.append("# OPC UA Tag Interface Specification\n\n");
        sb.append("| Tag Name | Node ID | Type | Mode | Interval | Unit | Critical |\n");
        sb.append("|----------|---------|------|------|----------|------|----------|\n");
        
        for (Map.Entry<String, TagDefinition> entry : TAGS.entrySet()) {
            TagDefinition tag = entry.getValue();
            sb.append(String.format("| %s | %s | %s | %s | %d | %s | %s |\n",
                entry.getKey(),
                tag.getNodeId(),
                tag.getType(),
                tag.getMode(),
                tag.getPollIntervalMs(),
                tag.getUnit(),
                tag.isCritical() ? "✓" : ""
            ));
        }
        
        return sb.toString();
    }
}