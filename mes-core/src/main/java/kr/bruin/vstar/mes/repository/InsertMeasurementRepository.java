package kr.bruin.vstar.mes.repository;

import kr.bruin.vstar.mes.domain.InsertMeasurement;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface InsertMeasurementRepository extends JpaRepository<InsertMeasurement, Long> {

    Optional<InsertMeasurement> findByUnitId(String unitId);

    boolean existsByUnitId(String unitId);
}
