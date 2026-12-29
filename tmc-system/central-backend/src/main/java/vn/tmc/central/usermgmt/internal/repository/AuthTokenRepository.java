package vn.tmc.central.usermgmt.internal.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import vn.tmc.central.usermgmt.internal.model.AuthToken;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface AuthTokenRepository extends JpaRepository<AuthToken, String> {
    Optional<AuthToken> findByTokenHash(String tokenHash);
    List<AuthToken> findByAccountIdAndPurposeAndUsedAtIsNull(String accountId, AuthToken.Purpose purpose);

    @Modifying
    @Query("update AuthToken t set t.usedAt = :now where t.accountId = :accountId and t.usedAt is null")
    int invalidateAllForAccount(@Param("accountId") String accountId, @Param("now") Instant now);
}
