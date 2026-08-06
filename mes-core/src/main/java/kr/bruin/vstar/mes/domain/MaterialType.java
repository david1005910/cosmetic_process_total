package kr.bruin.vstar.mes.domain;

/**
 * Material categories bound into a unit's genealogy.
 *
 * Mirrors the CHECK constraint on material_lot.type. Kept as a separate enum
 * rather than a mapped column type so that the stored value stays a plain
 * string the DB constraint can police.
 */
public enum MaterialType {
    BODY,
    VESSEL,
    CAP,
    SOLUTION;

    public static MaterialType from(String value) {
        if (value == null) {
            return null;
        }
        return MaterialType.valueOf(value.trim().toUpperCase());
    }
}
