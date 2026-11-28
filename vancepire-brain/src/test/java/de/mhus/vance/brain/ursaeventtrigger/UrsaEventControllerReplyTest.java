package de.mhus.vance.brain.ursaeventtrigger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/** What the event route answers: the event's own reply, or the standard body. */
class UrsaEventControllerReplyTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "p1";
    private static final String EVENT = "deploy";

    private UrsaEventService service;
    private UrsaEventController controller;
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        service = mock(UrsaEventService.class);
        when(service.trigger(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(
                        new UrsaEventService.UrsaEventTriggerResult("w-deploy", "run-1", null, "evt_1", Instant.EPOCH));
        // GET carries no body, so the mapper is never asked anything here.
        controller = new UrsaEventController(service, mock(ObjectMapper.class));
        request = mock(HttpServletRequest.class);
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn("/brain/" + TENANT + "/event/" + PROJECT + "/" + EVENT);
    }

    @Test
    void anEventWithAReplyAnswersWithIt_andStillRunsTheAction() {
        when(service.replyOf(TENANT, PROJECT, EVENT))
                .thenReturn(java.util.Optional.of(
                        new de.mhus.vance.shared.ursaevents.WebhookReplySpec(202, "text/plain", "Working on it")));

        var answer = controller.triggerGet(TENANT, PROJECT, EVENT, request);

        assertThat(answer.getStatusCode().value()).isEqualTo(202);
        assertThat(answer.getBody()).isEqualTo("Working on it");
        assertThat(answer.getHeaders().getContentType().toString()).startsWith("text/plain");
        verify(service).trigger(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void anEventWithoutAReplyAnswersWithTheStandardBody() {
        var answer = controller.triggerGet(TENANT, PROJECT, EVENT, request);

        assertThat(answer.getStatusCode().value()).isEqualTo(200);
        assertThat(((de.mhus.vance.api.ursaevents.EventTriggerResponse) answer.getBody()).getWorkflowRunId())
                .isEqualTo("run-1");
    }
}
