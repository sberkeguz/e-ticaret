package com.sarikaya.e_ticaret;

import com.sarikaya.e_ticaret.messaging.RabbitTestBroker;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.Network;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * Spring testleri için geçici PostgreSQL ve RabbitMQ. Bağlantı ayarları (url, kullanıcı, şifre)
 * otomatik bu konteynerlere yönlenir; geliştirme veritabanındaki gerçek siparişlere ve outbox'a,
 * geliştirme RabbitMQ'sundaki kuyruklara dokunulmaz.
 *
 * Backend RabbitMQ topolojisi tanımlamaz: exchange ve kuyrukları compose'daki gibi docker/rabbitmq/*.sh
 * kurulum betikleri kurar (RabbitTestBroker). Spring yönetici kullanıcıyla bağlanır; testler iyzico-service
 * ve cargo-service'i bu bağlantıyla taklit eder. Dar izinler RabbitPermissionsIntegrationTest'te denenir.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestContainers {

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer("postgres:17-alpine");
    }

    /** Betikler Spring bağlanmadan önce çalışır; konteyner burada başlatılır (Spring'in start çağrısı etkisizdir). */
    @Bean
    @ServiceConnection
    RabbitMQContainer rabbitmq() {
        Network network = Network.newNetwork();
        RabbitMQContainer rabbit = RabbitTestBroker.container(network);
        rabbit.start();
        RabbitTestBroker.runInitScripts(network);
        return rabbit;
    }
}
