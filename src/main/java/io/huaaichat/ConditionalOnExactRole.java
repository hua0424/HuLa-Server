package io.huaaichat;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Map;

@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Conditional(ConditionalOnExactRole.ExactRoleCondition.class)
public @interface ConditionalOnExactRole {
    AichatRole value();

    final class ExactRoleCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Map<String, Object> attrs = metadata.getAnnotationAttributes(ConditionalOnExactRole.class.getName());
            if (attrs == null) {
                return true;
            }
            AichatRole required = (AichatRole) attrs.get("value");
            return AichatRole.from(context.getEnvironment()) == required;
        }
    }
}
