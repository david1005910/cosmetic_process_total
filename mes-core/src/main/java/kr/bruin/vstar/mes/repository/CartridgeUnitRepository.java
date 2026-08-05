package kr.bruin.vstar.mes.repository;

import kr.bruin.vstar.mes.domain.CartridgeUnit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface CartridgeUnitRepository extends JpaRepository<CartridgeUnit, Long> {
    
    Optional<CartridgeUnit> findByUnitId(String unitId);
    
    @Query("SELECT u FROM CartridgeUnit u WHERE u.startedAt BETWEEN :from AND :to ORDER BY u.startedAt")
    List<CartridgeUnit> findByPeriod(@Param("from") Instant from, @Param("to") Instant to);
    
    @Query("SELECT u FROM CartridgeUnit u WHERE u.blisterPackId = :packId ORDER BY u.pocketIndex")
    List<CartridgeUnit> findByBlisterPackId(@Param("packId") String blisterPackId);
    
    @Query("SELECT u FROM CartridgeUnit u WHERE " +
           "(u.bodyLot.id = :lotId OR u.vesselLot.id = :lotId OR " +
           "u.capLot.id = :lotId OR u.solutionLot.id = :lotId) " +
           "ORDER BY u.startedAt DESC")
    List<CartridgeUnit> findByMaterialLot(@Param("lotId") Long lotId);
    
    @Query("SELECT u FROM CartridgeUnit u WHERE u.state = :state ORDER BY u.startedAt DESC")
    List<CartridgeUnit> findByState(@Param("state") String state);
    
    @Query("SELECT COUNT(u) FROM CartridgeUnit u WHERE " +
           "u.startedAt BETWEEN :from AND :to AND u.qualityStatus = 'PASSED'")
    Long countPassedUnits(@Param("from") Instant from, @Param("to") Instant to);
    
    @Query("SELECT COUNT(u) FROM CartridgeUnit u WHERE " +
           "u.startedAt BETWEEN :from AND :to")
    Long countTotalUnits(@Param("from") Instant from, @Param("to") Instant to);
    
    @Query(value = "SELECT " +
           "DATE_TRUNC('hour', started_at) as hour, " +
           "COUNT(*) as total, " +
           "COUNT(*) FILTER (WHERE quality_status = 'PASSED') as passed, " +
           "AVG(EXTRACT(EPOCH FROM (completed_at - started_at))) as avg_cycle_seconds " +
           "FROM cartridge_unit " +
           "WHERE started_at BETWEEN :from AND :to " +
           "GROUP BY DATE_TRUNC('hour', started_at) " +
           "ORDER BY hour", nativeQuery = true)
    List<Object[]> getHourlyProduction(@Param("from") Instant from, @Param("to") Instant to);
}