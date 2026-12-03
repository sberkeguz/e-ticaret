package com.sarikaya.e_ticaret.messaging;

import com.rabbitmq.client.Channel;
import org.springframework.amqp.AmqpIOException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.ChannelProxy;
import org.springframework.amqp.rabbit.core.RabbitOperations;

import java.io.IOException;

/**
 * Mesajı yayınlar ve RabbitMQ onayını, yayının yapıldığı GERÇEK kanalda bekler.
 *
 * {@code operations.waitForConfirmsOrDie} bunun için güvenli değildir: kanal yayından sonra kapanırsa Spring'in
 * vekil kanalı arkaya sessizce yeni bir kanal açar, yeni kanalda bekleyen mesaj olmadığından bekleme başarılı döner
 * ve kaybolan mesaj gönderilmiş sayılır. Kapalı gerçek kanal ise her zaman hata verir. Hata durumunda mesaj
 * RabbitMQ'ya ulaşmış olabilir (en az bir kez); başarı dönüşü ise her zaman gerçek onaydır.
 */
public final class ConfirmedPublisher {
    private ConfirmedPublisher() {
    }

    /** Onay gelmezse (kanal kapandı, nack, zaman aşımı) hata fırlatır. */
    public static void send(RabbitOperations rabbit, String exchange, String routingKey, Message message, long timeoutMs) {
        rabbit.invoke(operations -> operations.execute(channel -> {
            Channel before = openRawChannel(channel);
            operations.send(exchange, routingKey, message);
            if (rawChannel(channel) != before) {
                throw new AmqpIOException(new IOException("Kanal yayın sırasında kapandı; onay alınamadı"));
            }
            before.waitForConfirmsOrDie(timeoutMs);
            return null;
        }));
    }

    /** Vekilin arkasındaki açık gerçek kanal; kapanmışsa önce yenisi açtırılır. */
    public static Channel openRawChannel(Channel channel) {
        channel.getChannelNumber(); // zararsız çağrı: vekil, kapalı kanalın yerine yenisini açar
        Channel raw = rawChannel(channel);
        if (raw == null || !raw.isOpen()) {
            throw new AmqpIOException(new IOException("RabbitMQ kanalı açık değil"));
        }
        return raw;
    }

    private static Channel rawChannel(Channel channel) {
        return channel instanceof ChannelProxy proxy ? proxy.getTargetChannel() : channel;
    }
}
