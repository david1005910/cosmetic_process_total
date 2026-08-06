package kr.bruin.vstar.mes.repository;

import kr.bruin.vstar.mes.domain.MaterialLot;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface MaterialLotRepository extends JpaRepository<MaterialLot, Long> {

    Optional<MaterialLot> findByLotNo(String lotNo);

    List<MaterialLot> findByType(String type);

    /**
     * The lot of a given type that was active most recently.
     *
     * Genealogy binds the lot that was active when the unit passed the station,
     * so this is only ever used to resolve "current" at ingest time — never to
     * back-fill a unit whose lot was already bound.
     */
    @Query("SELECT m FROM MaterialLot m WHERE m.type = :type AND m.qualityStatus = 'PASSED' " +
           "ORDER BY m.receivedAt DESC")
    List<MaterialLot> findActiveByType(@Param("type") String type);
}
