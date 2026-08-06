package kr.bruin.vstar.mes.domain;

/**
 * Quality verdict on a finished unit — the value stored in
 * cartridge_unit.quality_status.
 *
 * PENDING is the initial state; a unit only leaves it once ST07 vision has
 * ruled. Corrections are made by appending a new record, never by rewriting
 * this field (Constitution III).
 */
public enum UnitStatus {
    PENDING,
    PASSED,
    REJECT;

    /** Alias kept for callers that speak in terms of a pass verdict. */
    public static final UnitStatus PASS = PASSED;

    public static UnitStatus from(String value) {
        if (value == null) {
            return PENDING;
        }
        String normalized = value.trim().toUpperCase();
        if ("PASS".equals(normalized)) {
            return PASSED;
        }
        if ("REJECTED".equals(normalized)) {
            return REJECT;
        }
        try {
            return UnitStatus.valueOf(normalized);
        } catch (IllegalArgumentException e) {
            return PENDING;
        }
    }
}
