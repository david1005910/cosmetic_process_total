package kr.bruin.vstar.mes.repository;

import kr.bruin.vstar.mes.domain.ProductionEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

@Repository
public interface ProductionEventRepository extends JpaRepository<ProductionEvent, Long> {

    /**
     * Events of one type overlapping the window.
     *
     * Matches on startedAt so an event that began before the window but is
     * still open is not silently excluded from the SAT denominator.
     */
    @Query("SELECT e FROM ProductionEvent e WHERE e.eventType = :eventType " +
           "AND e.startedAt BETWEEN :from AND :to ORDER BY e.startedAt")
    List<ProductionEvent> findByEventTypeAndPeriod(@Param("eventType") String eventType,
                                                   @Param("from") Instant from,
                                                   @Param("to") Instant to);

    @Query("SELECT e FROM ProductionEvent e WHERE e.startedAt BETWEEN :from AND :to " +
           "ORDER BY e.startedAt")
    List<ProductionEvent> findByPeriod(@Param("from") Instant from, @Param("to") Instant to);
}
