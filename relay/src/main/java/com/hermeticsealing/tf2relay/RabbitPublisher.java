package com.hermeticsealing.tf2relay;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.logging.Logger;

final class RabbitPublisher implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(RabbitPublisher.class.getName());

    private final RelayConfig config;
    private Connection connection;
    private Channel channel;

    RabbitPublisher(RelayConfig config) {
        this.config = config;
    }

    void connect() throws Exception {
        close();

        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(config.brokerHost);
        factory.setPort(config.brokerPort);
        factory.setUsername(config.brokerUsername);
        factory.setPassword(config.brokerPassword);
        factory.setVirtualHost(config.brokerVirtualHost);
        factory.setAutomaticRecoveryEnabled(true);
        factory.setTopologyRecoveryEnabled(true);

        connection = factory.newConnection("tf2-event-relay");
        channel = connection.createChannel();
        channel.confirmSelect();

        if (config.declareTopology) {
            channel.exchangeDeclare(config.exchange, config.exchangeType, config.exchangeDurable);
            channel.queueDeclare(config.queue, config.queueDurable, false, false, null);
            channel.queueBind(config.queue, config.exchange, config.routingKey);
        }

        LOG.info(() -> "Connected to RabbitMQ at " + config.brokerHost + ":" + config.brokerPort);
    }

    void publish(JsonLineRecord record) throws Exception {
        ensureConnected();

        AMQP.BasicProperties properties = new AMQP.BasicProperties.Builder()
            .contentType("application/json")
            .contentEncoding("utf-8")
            .deliveryMode(2)
            .messageId(record.recordId().isBlank() ? record.sha256() : record.recordId())
            .timestamp(Date.from(Instant.now()))
            .type(record.recordType().isBlank() ? "tf2_game_event" : record.recordType())
            .build();

        channel.basicPublish(
            config.exchange,
            config.routingKey,
            true,
            properties,
            record.line().getBytes(StandardCharsets.UTF_8)
        );

        boolean confirmed = channel.waitForConfirms(config.publishConfirmTimeout.toMillis());
        if (!confirmed) {
            throw new IllegalStateException("RabbitMQ did not confirm publish before timeout");
        }
    }

    private void ensureConnected() throws Exception {
        if (connection == null || !connection.isOpen() || channel == null || !channel.isOpen()) {
            connect();
        }
    }

    @Override
    public void close() {
        closeChannel();
        closeConnection();
    }

    private void closeChannel() {
        if (channel == null) {
            return;
        }
        try {
            channel.close();
        } catch (Exception ignored) {
        } finally {
            channel = null;
        }
    }

    private void closeConnection() {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (Exception ignored) {
        } finally {
            connection = null;
        }
    }
}
