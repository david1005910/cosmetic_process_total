package kr.bruin.vstar.mes.repository;

import kr.bruin.vstar.mes.domain.Recipe;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Recipes are versioned, never edited — the schema blocks UPDATE and DELETE.
 * Lookups therefore always have to say which version they mean, or ask for the
 * newest approved one.
 */
@Repository
public interface RecipeRepository extends JpaRepository<Recipe, Long> {

    Optional<Recipe> findByRecipeCodeAndVersion(String recipeCode, Integer version);

    @Query("SELECT r FROM Recipe r WHERE r.status = 'APPROVED' ORDER BY r.version DESC")
    List<Recipe> findApprovedNewestFirst();

    @Query("SELECT r FROM Recipe r WHERE r.recipeCode = :code AND r.status = 'APPROVED' " +
           "ORDER BY r.version DESC")
    List<Recipe> findApprovedByCode(@Param("code") String recipeCode);
}
