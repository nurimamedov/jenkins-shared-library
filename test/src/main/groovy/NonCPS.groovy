import java.lang.annotation.ElementType
import java.lang.annotation.Retention
import java.lang.annotation.RetentionPolicy
import java.lang.annotation.Target

// Test-harness stub for Jenkins' com.cloudbees.groovy.cps.NonCPS so adapted vars that carry
// @NonCPS compile under plain Groovy. No runtime behaviour — CPS transform is Jenkins-only.
@Retention(RetentionPolicy.RUNTIME)
@Target([ElementType.METHOD, ElementType.CONSTRUCTOR, ElementType.TYPE])
@interface NonCPS {
}
