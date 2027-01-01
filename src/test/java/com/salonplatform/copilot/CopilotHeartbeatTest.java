package com.salonplatform.copilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonplatform.speech.SpeechService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CopilotHeartbeatTest {

    private static final String BEAT = ": keep-alive\n\n";

    private final CopilotService service = mock(CopilotService.class);
    private final CopilotController controller =
            new CopilotController(service, new ObjectMapper(), mock(SpeechService.class));
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    private interface Answer {
        void run(CopilotService.Events events) throws Exception;
    }

    private void chat(long heartbeatMillis, Answer answer) throws Exception {
        controller.heartbeatMillis = heartbeatMillis;
        CopilotService.Prepared prepared = mock(CopilotService.Prepared.class);
        when(service.prepare(any())).thenReturn(prepared);
        doAnswer(call -> {
            answer.run(call.getArgument(1));
            return null;
        }).when(service).run(any(CopilotService.Prepared.class), any());
        controller.chat(new CopilotController.ChatRequest(List.of()), response);
    }

    @Test
    void quietAnswerSendsKeepAlivesBetweenWholeEvents() throws Exception {
        chat(20, events -> {
            events.text("a");
            Thread.sleep(300);
            events.text("b");
        });
        String body = response.getContentAsString();
        assertThat(body).contains(BEAT);
        assertThat(body.replace(BEAT, ""))
                .isEqualTo("event: text\ndata: {\"t\":\"a\"}\n\nevent: text\ndata: {\"t\":\"b\"}\n\n");
    }

    @Test
    void quickAnswerHasNoKeepAlive() throws Exception {
        chat(15_000, events -> events.text("a"));
        assertThat(response.getContentAsString()).isEqualTo("event: text\ndata: {\"t\":\"a\"}\n\n");
    }

    @Test
    void nothingIsWrittenAfterTheRequestEnds() throws Exception {
        chat(20, events -> Thread.sleep(100));
        int length = response.getContentAsByteArray().length;
        Thread.sleep(200);
        assertThat(response.getContentAsByteArray()).hasSize(length);
    }

    @Test
    void keepAlivesStopWhenTheAnswerFails() {
        assertThatThrownBy(() -> chat(20, events -> {
            Thread.sleep(100);
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().equals("assistant-heartbeat"))
                .peek(t -> {
                    try {
                        t.join(1000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                })
                .filter(Thread::isAlive)).isEmpty();
    }
}
