package de.mhus.vance.shared.llmusage;

import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

/**
 * Moving a daily rollup row to another key. The row's {@code _id} <em>is</em> its key — a hash over
 * tenant, day, project, user, caller, recipe, model, currency and kind — so a change of project or
 * user is a re-key, never an update of one field: setting {@code userId} alone would leave the hash
 * naming the old user, and the next write of that day would insert a second row.
 *
 * <p>Shared by the project and the user maintenance handlers, which differ only in which of the two
 * key fields they move.
 */
final class LlmUsageBuckets {

    private LlmUsageBuckets() {}

    /**
     * The key {@code row} has under {@code projectId} and {@code userId} — computed by the document's
     * own {@code bucketId}, never re-derived here. A second hashing of the same material is a second
     * truth waiting to disagree.
     */
    static String targetBucketId(LlmUsageDailyDocument row, String projectId, String userId) {
        return LlmUsageDailyDocument.bucketId(
                row.getTenantId(),
                row.getDay(),
                projectId,
                userId,
                row.getCaller(),
                row.getRecipeName(),
                row.getProviderModel(),
                row.getCurrency(),
                row.getKind());
    }

    /**
     * Adds {@code row} onto the rollup of the same key under {@code projectId} / {@code userId}
     * (created when absent), then removes it. Target first: a crash in between double-counts one row,
     * which errs towards the budget holding; the other order would lose it.
     */
    static void mergeInto(MongoTemplate mongoTemplate, LlmUsageDailyDocument row, String projectId, String userId) {
        String targetId = targetBucketId(row, projectId, userId);
        Update update = new Update()
                .setOnInsert("tenantId", row.getTenantId())
                .setOnInsert("day", row.getDay())
                .setOnInsert("projectId", projectId)
                .setOnInsert("userId", userId)
                .setOnInsert("caller", row.getCaller())
                .setOnInsert("recipeName", row.getRecipeName())
                .setOnInsert("providerModel", row.getProviderModel())
                .setOnInsert("currency", row.getCurrency())
                .setOnInsert("kind", row.getKind())
                .inc("calls", row.getCalls())
                .inc("tokensIn", row.getTokensIn())
                .inc("tokensOut", row.getTokensOut())
                .inc("cacheReadTokens", row.getCacheReadTokens())
                .inc("implicitCacheReadTokens", row.getImplicitCacheReadTokens())
                .inc("cacheWriteTokens", row.getCacheWriteTokens())
                .inc("cacheWrite1hTokens", row.getCacheWrite1hTokens())
                .inc("images", row.getImages())
                .inc("costInputMicros", row.getCostInputMicros())
                .inc("costOutputMicros", row.getCostOutputMicros())
                .inc("costCacheReadMicros", row.getCostCacheReadMicros())
                .inc("costCacheWriteMicros", row.getCostCacheWriteMicros())
                .inc("costTotalMicros", row.getCostTotalMicros())
                .inc("callsFailed", row.getCallsFailed())
                .inc("tokensInFailed", row.getTokensInFailed())
                .inc("tokensOutFailed", row.getTokensOutFailed())
                .inc("costFailedMicros", row.getCostFailedMicros())
                .inc("unpricedCalls", row.getUnpricedCalls())
                .inc("unpricedTokensIn", row.getUnpricedTokensIn())
                .inc("unpricedTokensOut", row.getUnpricedTokensOut())
                .inc("unmeasuredCalls", row.getUnmeasuredCalls());
        if (row.getFirstAt() != null) {
            update.min("firstAt", row.getFirstAt());
        }
        if (row.getLastAt() != null) {
            update.max("lastAt", row.getLastAt());
        }
        if (row.getExpiresAt() != null) {
            update.setOnInsert("expiresAt", row.getExpiresAt());
        }
        mongoTemplate.upsert(new Query(Criteria.where("_id").is(targetId)), update, LlmUsageDailyDocument.class);
        mongoTemplate.remove(new Query(Criteria.where("_id").is(row.getBucketId())), LlmUsageDailyDocument.class);
    }
}
