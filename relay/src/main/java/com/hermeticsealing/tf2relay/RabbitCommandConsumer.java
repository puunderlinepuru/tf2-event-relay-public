package com.hermeticsealing.tf2relay;

import com.hermeticsealing.tf2relay.CommandMessageTranslator.InvalidCommandException;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.DeliverCallback;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

final class RabbitCommandConsumer implements Runnable {
    private static final Logger LOG = Logger.getLogger(RabbitCommandConsumer.class.getName());

    private final RelayConfig config;
    private final AtomicBoolean running;

    RabbitCommandConsumer(RelayConfig config, AtomicBoolean running) {
        this.config = config;
        this.running = running;
    }

    @Override
    public void run() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                consumeUntilDisconnected();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                LOG.log(Level.WARNING, "Command consumer failed; will reconnect", e);
            }

            if (!sleepBeforeReconnect()) {
                return;
            }
        }
    }

    private void consumeUntilDisconnected() throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(config.brokerHost);
        factory.setPort(config.brokerPort);
        factory.setUsername(config.brokerUsername);
        factory.setPassword(config.brokerPassword);
        factory.setVirtualHost(config.brokerVirtualHost);
        factory.setAutomaticRecoveryEnabled(true);
        factory.setTopologyRecoveryEnabled(true);

        CommandMessageTranslator translator = new CommandMessageTranslator(
            config.commandMaxLineBytes,
            config.commandMaxTtl.toSeconds()
        );
        Map<String, CommandFileWriter> writers = new HashMap<>();
        for (CommandTarget target : config.commandTargets) {
            writers.put(target.id(), new CommandFileWriter(target.file(), config.commandFileMaxBytes));
        }

        try (Connection connection = factory.newConnection("tf2-command-relay");
             Channel channel = connection.createChannel()) {
            if (config.commandDeclareTopology) {
                channel.exchangeDeclare(
                    config.commandExchange,
                    config.commandExchangeType,
                    config.commandExchangeDurable
                );
                channel.queueDeclare(config.commandQueue, config.commandQueueDurable, false, false, null);
                channel.queueBind(config.commandQueue, config.commandExchange, config.commandRoutingKey);
            }

            channel.basicQos(1);
            DeliverCallback callback = (consumerTag, delivery) -> {
                long deliveryTag = delivery.getEnvelope().getDeliveryTag();
                try {
                    TranslatedCommand command = translator.translate(delivery.getBody());
                    CommandFileWriter writer = writers.get(command.recipient());
                    if (writer == null) {
                        throw new InvalidCommandException("unknown recipient: " + command.recipient());
                    }
                    writer.append(command.line());
                    channel.basicAck(deliveryTag, false);
                    LOG.info(() -> "Wrote command recipient=" + command.recipient()
                        + " id=" + command.id()
                        + " message_id=" + printable(delivery.getProperties().getMessageId()));
                } catch (InvalidCommandException e) {
                    LOG.warning(() -> "Rejecting invalid command message_id="
                        + printable(delivery.getProperties().getMessageId()) + ": " + e.getMessage());
                    channel.basicReject(deliveryTag, false);
                } catch (Exception e) {
                    LOG.log(Level.WARNING, "Could not dispatch command; requeueing it", e);
                    channel.basicNack(deliveryTag, false, true);
                }
            };

            channel.basicConsume(config.commandQueue, false, callback, consumerTag -> { });
            LOG.info(() -> "Consuming server commands from queue " + config.commandQueue);

            while (running.get() && connection.isOpen() && !Thread.currentThread().isInterrupted()) {
                Thread.sleep(1000);
            }
        }
    }

    private boolean sleepBeforeReconnect() {
        if (!running.get() || Thread.currentThread().isInterrupted()) {
            return false;
        }
        try {
            Thread.sleep(config.reconnectDelay.toMillis());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static String printable(String value) {
        return value == null || value.isBlank() ? "(none)" : value;
    }
}
