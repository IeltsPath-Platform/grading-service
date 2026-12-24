package com.ieltspath.grading.infrastructure.messaging;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** A queue added without a route would fill up unseen: not listed, not measured, not replayable. */
class DeadLetterReplayConfigTest {
    @Test
    void everyDeadLetterQueueThisServiceDeclaresHasARoute() {
        Set<String> declared = Stream.of(new UserDeletionMessagingConfig().gradingUserDeletedTopology(1),
                        new WritingGradingMessagingConfig().writingGradingTopology(1),
                        new SpeakingGradingMessagingConfig().speakingGradingTopology(1))
                .flatMap(topology -> topology.getDeclarablesByType(Queue.class).stream())
                .map(Queue::getName).filter(name -> name.endsWith(".dlq")).collect(Collectors.toSet());

        var replayer = new DeadLetterReplayConfig()
                .gradingDeadLetterReplayer(mock(ConnectionFactory.class), mock(AmqpAdmin.class));

        assertThat(declared).hasSize(3);
        assertThat(replayer.routes()).extracting(route -> route.deadLetterQueue())
                .containsExactlyInAnyOrderElementsOf(declared);
    }
}
