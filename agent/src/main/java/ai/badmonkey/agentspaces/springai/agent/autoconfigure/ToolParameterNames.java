/*
 * Copyright 2026 Bad Monkey, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.badmonkey.agentspaces.springai.agent.autoconfigure;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationContext;
import org.springframework.util.ClassUtils;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Objects;

/**
 * SAA-S-10: Spring AI matches a tool call's arguments to a {@code @Tool} method's parameters by name, and a class
 * compiled without parameter names receives {@code null} arguments with no error. This warns once per such method at
 * startup, naming the class and the compiler flag.
 */
public class ToolParameterNames implements SmartInitializingSingleton {

    private static final System.Logger LOG = System.getLogger(ToolParameterNames.class.getName());

    private final ApplicationContext context;

    public ToolParameterNames(ApplicationContext context) {
        this.context = Objects.requireNonNull(context, "context");
    }

    @Override
    public void afterSingletonsInstantiated() {
        for (String name : context.getBeanDefinitionNames()) {
            Class<?> type = context.getType(name, false);
            if (type == null) {
                continue;
            }
            for (Method method : ClassUtils.getUserClass(type).getMethods()) {
                if (method.isAnnotationPresent(Tool.class) && method.getParameterCount() > 0
                        && !method.getParameters()[0].isNamePresent()) {
                    LOG.log(System.Logger.Level.WARNING, "@Tool " + method.getDeclaringClass().getName() + "."
                            + method.getName() + " was compiled without parameter names, so its tool arguments arrive"
                            + " as null; compile with -parameters (Gradle: groovyOptions.parameters = true for Groovy)");
                }
            }
        }
    }

    /** Whether a method's parameter names were compiled in; for tests. */
    static boolean namesPresent(Method method) {
        for (Parameter p : method.getParameters()) {
            if (!p.isNamePresent()) {
                return false;
            }
        }
        return true;
    }
}
