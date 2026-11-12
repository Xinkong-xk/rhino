package org.mozilla.javascript.mapped;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

public interface JavascriptMappingNamespaceProvider {

    int getCurrentNamespace();

    int getNamedNamespace();

    int getOfficialNamespace();

    String mapClassName(Class<?> type, int namespace);

    String mapClassName(
        String className,
        int sourceNamespace,
        int targetNamespace
    );

    String mapClassNameToRuntime(String className);

    String mapClassNameToRuntime(String className, int sourceNamespace);

    String mapMethodName(Method method, int namespace);

    String mapFieldName(Field field, int namespace);
}