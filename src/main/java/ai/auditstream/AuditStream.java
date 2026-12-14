package ai.auditstream;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class AuditStream {
    public static void main(String[] args) {
        SpringApplication.run(AuditStream.class, args);
    }

    @Bean
    NewTopic riskTopic() {
        return TopicBuilder.name("risk-v1").partitions(3).replicas(1).build();
    }
}
