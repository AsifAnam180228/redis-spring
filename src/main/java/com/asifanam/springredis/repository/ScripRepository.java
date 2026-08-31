package com.asifanam.springredis.repository;

import com.asifanam.springredis.entity.Scrip;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.Optional;

public interface ScripRepository extends JpaRepository<Scrip, String> {
    /**
     * Simulates an expensive multi-join query.
     */
    @Query(value = "SELECT s.* FROM scrip s, pg_sleep(0.3) WHERE s.code = :code",
            nativeQuery = true)
    Optional<Scrip> findByCodeSlow(@Param("code") String code);

    @Modifying
    @Query("update Scrip s set s.lastPrice = :px, s.updatedAt = current_timestamp where s.code = :code")
    int updatePrice(@Param("code") String code, @Param("px") BigDecimal px);
}
