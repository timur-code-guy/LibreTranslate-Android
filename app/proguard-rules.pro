-dontwarn java.beans.BeanDescriptor
-dontwarn java.beans.BeanInfo
-dontwarn java.beans.IntrospectionException
-dontwarn java.beans.Introspector
-dontwarn java.beans.PropertyDescriptor
-dontwarn javax.lang.model.SourceVersion

# Rhino locates these bridges with Class.forName using their literal names.
-keep class org.mozilla.javascript.VMBridge_custom { public <init>(); }
-keep class org.mozilla.javascript.jdk15.VMBridge_jdk15 { public <init>(); }
-keep class org.mozilla.javascript.jdk13.VMBridge_jdk13 { public <init>(); }
-keep class org.mozilla.javascript.jdk11.VMBridge_jdk11 { public <init>(); }
