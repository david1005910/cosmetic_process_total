package kr.bruin.vstar.mes.repository;

import kr.bruin.vstar.mes.domain.SatEvaluation;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

/**
 * SAT judgment snapshots.
 *
 * Read and insert only. The schema blocks UPDATE and DELETE outright, so no
 * mutating method belongs here — a correction is a new evaluation, never an
 * edit of an old one (Constitution III).
 */
@Repository
public interface SatEvaluationRepository extends JpaRepository<SatEvaluation, Long> {

    @Query("SELECT s FROM SatEvaluation s WHERE s.periodTo BETWEEN :from AND :to " +
           "ORDER BY s.periodTo DESC")
    List<SatEvaluation> findByPeriodToBetween(@Param("from") Instant from, @Param("to") Instant to);

    @Query("SELECT s FROM SatEvaluation s ORDER BY s.evaluatedAt DESC")
    List<SatEvaluation> findAllMostRecentFirst();
}
