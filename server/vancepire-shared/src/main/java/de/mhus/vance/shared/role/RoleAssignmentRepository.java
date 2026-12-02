package de.mhus.vance.shared.role;

import de.mhus.vance.api.roles.RoleScopeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.mongodb.repository.MongoRepository;

/**
 * Package-private data access for {@link RoleAssignmentDocument} — only
 * {@link RoleAssignmentService} (data sovereignty) touches it.
 */
interface RoleAssignmentRepository extends MongoRepository<RoleAssignmentDocument, String> {

    List<RoleAssignmentDocument> findByTenantIdAndScopeTypeAndScopeId(
            String tenantId, RoleScopeType scopeType, String scopeId);

    List<RoleAssignmentDocument> findByTenantIdAndSubjectId(String tenantId, String subjectId);

    Optional<RoleAssignmentDocument> findByTenantIdAndScopeTypeAndScopeIdAndSubjectId(
            String tenantId, RoleScopeType scopeType, String scopeId, String subjectId);
}
