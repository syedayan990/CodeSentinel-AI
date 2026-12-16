package in.CodeSentinel.CodeSentinel_AI;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class CodeSentinelAiApplication {

	public static void main(String[] args) {
		SpringApplication.run(CodeSentinelAiApplication.class, args);
	}

}
