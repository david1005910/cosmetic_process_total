package kr.bruin.vstar.mes.repository;

import kr.bruin.vstar.mes.domain.DispenseMeasurement;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface DispenseMeasurementRepository extends JpaRepository<DispenseMeasurement, Long> {

    /**
     * One dispense row per unit — a unit passes through exactly one of the five
     * ST05 channels, so this is Optional, not List.
     */
    Optional<DispenseMeasurement> findByUnitId(String unitId);

    boolean existsByUnitId(String unitId);

    /**
     * Per-channel series for SPC.
     *
     * Constitution VI: channels are never pooled. Each channel has its own pump,
     * nozzle and tubing, so pooling absorbs a single-channel drift into common-
     * cause spread and hides it. Callers ask for one channel at a time.
     */
    @Query("SELECT d FROM DispenseMeasurement d WHERE d.channel = :channel " +
           "AND d.measuredAt BETWEEN :from AND :to ORDER BY d.measuredAt")
    List<DispenseMeasurement> findByChannelAndPeriod(@Param("channel") int channel,
                                                     @Param("from") Instant from,
                                                     @Param("to") Instant to);

    @Query("SELECT d FROM DispenseMeasurement d WHERE d.measuredAt BETWEEN :from AND :to " +
           "ORDER BY d.measuredAt")
    List<DispenseMeasurement> findByPeriod(@Param("from") Instant from, @Param("to") Instant to);

    /** AC-4: share of rows carrying a measured plasma-to-dispense elapsed time. */
    @Query("SELECT COUNT(d) FROM DispenseMeasurement d WHERE d.measuredAt BETWEEN :from AND :to " +
           "AND d.plasmaToDispenseMs IS NOT NULL")
    Long countWithElapsedTime(@Param("from") Instant from, @Param("to") Instant to);
}
