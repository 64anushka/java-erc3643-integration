package bondpoc;

import bondpoc.config.AppProperties;
import bondpoc.config.ApprovalListenerProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties({AppProperties.class, ApprovalListenerProperties.class,
        bondpoc.config.ReconcileProperties.class})
public class BondApplication {
    public static void main(String[] args) {
        SpringApplication.run(BondApplication.class, args);
    }
}
