package de.mhus.vance.shared.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.session.SessionService;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationResults;

/** Batched per-session message count used by the session list. */
class ChatMessageServiceCountConversationTest {

    private MongoTemplate mongoTemplate;
    private ChatMessageService service;

    @BeforeEach
    void setUp() {
        mongoTemplate = mock(MongoTemplate.class);
        service = new ChatMessageService(
                mock(ChatMessageRepository.class),
                mongoTemplate,
                mock(SessionService.class),
                mock(ApplicationEventPublisher.class));
    }

    @Test
    void emptySessionSet_skipsQuery() {
        assertThat(service.countConversationBySessions("t", List.of())).isEmpty();
        verifyNoInteractions(mongoTemplate);
    }

    @Test
    @SuppressWarnings("unchecked")
    void mapsGroupRowsToCounts() {
        AggregationResults<Document> res = mock(AggregationResults.class);
        when(res.getMappedResults())
                .thenReturn(
                        List.of(new Document("_id", "s1").append("n", 12), new Document("_id", "s2").append("n", 3L)));
        when(mongoTemplate.aggregate(any(Aggregation.class), eq(ChatMessageDocument.class), eq(Document.class)))
                .thenReturn(res);

        Map<String, Long> out = service.countConversationBySessions("t", List.of("s1", "s2", "s3"));

        assertThat(out).containsEntry("s1", 12L).containsEntry("s2", 3L).doesNotContainKey("s3");
    }
}
