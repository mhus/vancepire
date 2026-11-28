package de.mhus.vance.shared.role.request;

import de.mhus.vance.api.roles.RoleScopeType;
import java.time.Instant;
import java.util.List;
import org.springframework.data.mongodb.repository.MongoRepository;

/**
 * Package-private data access for {@link RoleRequestDocument} — only
 * {@link RoleRequestService} (data sovereignty) touches it.
 */
interface RoleRequestRepository extends MongoRepository<RoleRequestDocument, String> {

    /**
     * Candidates for idempotent reuse. Operation and role are matched in the
     * service rather than here — the role is null for revokes, and one list
     * query beats several derived methods.
     */
    List<RoleRequestDocument> findByTenantIdAndStatusAndScopeTypeAndScopeIdAndSubjectId(
            String tenantId,
            RoleRequestStatus status,
            RoleScopeType scopeType,
            String scopeId,
            String subjectId);

    List<RoleRequestDocument> findByTenantIdAndSubjectIdAndStatus(
            String tenantId, String subjectId, RoleRequestStatus status);

    List<RoleRequestDocument> findByStatusAndCreatedAtBefore(RoleRequestStatus status, Instant cutoff);
}
