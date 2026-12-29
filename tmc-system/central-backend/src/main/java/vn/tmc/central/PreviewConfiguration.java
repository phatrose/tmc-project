package vn.tmc.central;
import tools.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.context.annotation.*;
import org.springframework.security.crypto.password.PasswordEncoder;
import vn.tmc.central.usermgmt.api.TokenIssuerPort;
/** PHỤ TRÁCH: Task 8. Test-only wiring; attendance remains in memory. */
@Configuration(proxyBeanMethods=false) @Profile({"integration-preview", "production"})
public class PreviewConfiguration {
 @Bean PasswordEncoder passwordEncoder(){return new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder();}
 @Bean TokenIssuerPort actionGrantIssuer(Clock clock, ObjectMapper objectMapper,
        @org.springframework.beans.factory.annotation.Value("${TMC_ACTION_GRANT_KEYSTORE_PATH:}") String keystorePath,
        org.springframework.core.env.Environment env){
  boolean production = env.acceptsProfiles(org.springframework.core.env.Profiles.of("production"));
  if (production && (keystorePath == null || keystorePath.isBlank())) {
   throw new IllegalStateException("TMC_ACTION_GRANT_KEYSTORE_PATH is required in production profile");
  }
  java.nio.file.Path resolved = (keystorePath != null && !keystorePath.isBlank())
          ? java.nio.file.Path.of(keystorePath)
          : java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "tmc-preview-keystore", "action-grant-key.json");
  return new Es256ActionGrantIssuer("action-grant-es256-v1", clock, objectMapper, resolved);
 }
}
