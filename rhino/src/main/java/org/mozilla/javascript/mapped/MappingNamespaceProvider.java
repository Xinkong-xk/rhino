package org.mozilla.javascript.mapped;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

public interface MappingNamespaceProvider {

    int getCurrentNamespace();

    int getNamedNamespace();

    int getOfficialNamespace();

    String mapClassName(Class<?> type, int namespace);

    String mapMethodName(Method method, int namespace);

    String mapFieldName(Field field, int namespace);
}