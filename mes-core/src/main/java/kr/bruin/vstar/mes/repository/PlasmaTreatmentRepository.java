package kr.bruin.vstar.mes.repository;

import kr.bruin.vstar.mes.domain.PlasmaTreatment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface PlasmaTreatmentRepository extends JpaRepository<PlasmaTreatment, Long> {

    /**
     * One plasma treatment per unit. Returning Optional rather than List is the
     * idempotency guard the ingest path relies on: a redelivered ST04 snapshot
     * finds the existing row and returns instead of inserting a duplicate.
     */
    Optional<PlasmaTreatment> findByUnitId(String unitId);

    boolean existsByUnitId(String unitId);

    @Query("SELECT p FROM PlasmaTreatment p WHERE p.measuredAt BETWEEN :from AND :to ORDER BY p.measuredAt")
    List<PlasmaTreatment> findByPeriod(@Param("from") Instant from, @Param("to") Instant to);
}
