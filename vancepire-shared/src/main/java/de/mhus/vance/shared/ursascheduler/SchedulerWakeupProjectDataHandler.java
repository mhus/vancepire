package de.mhus.vance.shared.ursascheduler;

import de.mhus.vance.shared.project.maintenance.ProjectDataHandler;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Component;

/**
 * The "next fire" index rows of a project.
 *
 * <p>Derived data, so a rename does not move it: the rows of the old name are
 * removed and the reconcile writes the new ones from the renamed project's
 * scheduler documents. Leaving them would make the index wake a project name
 * that no longer exists.
 */
@Component
@RequiredArgsConstructor
public class SchedulerWakeupProjectDataHandler implements ProjectDataHandler {

    private final MongoTemplate mongoTemplate;

    @Override
    public String id() {
        return "scheduler-wakeups";
    }

    @Override
    public Set<String> collections() {
        return Set.of(mongoTemplate.getCollectionName(SchedulerWakeupDocument.class));
    }

    @Override
    public int order() {
        return 2000;
    }

    @Override
    public long count(String tenantId, String projectId) {
        return mongoTemplate.count(scope(tenantId, projectId), SchedulerWakeupDocument.class);
    }

    @Override
    public long delete(String tenantId, String projectId) {
        return mongoTemplate
                .remove(scope(tenantId, projectId), SchedulerWakeupDocument.class)
                .getDeletedCount();
    }

    @Override
    public long rename(String tenantId, String projectId, String newProjectId) {
        return delete(tenantId, projectId);
    }

    private static Query scope(String tenantId, String projectId) {
        return new Query(
                Criteria.where("tenantId").is(tenantId).and("projectId").is(projectId));
    }
}
