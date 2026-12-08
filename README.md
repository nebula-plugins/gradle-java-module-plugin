# Gradle Java Module Plugin

Adopt Java modules using the existing Gradle project model, without maintaining `module-info.java` by hand. Descriptors participate in normal compilation and packaging. Projects that are not ready continue using the classpath with a stable automatic module name.

The companion Java access plugin propagates access declarations to compilation, tests and applications.

This project is under development and has not been released.

## Applying the Plugin

Apply the plugin alongside a Java plugin:

```kotlin
plugins {
    `java-library`
    id("com.netflix.nebula.java-module") version "<version>"
}

group = "com.example"
```

## Module Descriptors

The main source set receives a descriptor based on these conventions:

- Module names come from project coordinates: `com.example:library` becomes `com.example.library`, and `com.netflix.spectator:spectator-ext-jvm` becomes `com.netflix.spectator.ext.jvm`. With an empty group, the project name alone is used: `demo-app` becomes `demo.app`.
- Direct dependencies become module requirements according to their Gradle declaration.
- All source packages are exported.
- `META-INF/services` entries become service-provider declarations.

| Dependency declaration | Generated requirement |
| --- | --- |
| `implementation` | `requires` |
| `api` | `requires transitive` |
| `compileOnly` | `requires static` |
| `compileOnlyApi` | `requires static transitive` |

Use `java.modularity.descriptor` to declare system-module requirements, service uses, exports, opens and providers:

```kotlin
java {
    modularity {
        descriptor {
            requires("java.sql")
            requires("java.compiler") {
                staticPhase = true
                transitive = true
            }
            exports("com.example.api")
            opens("com.example.internal") {
                targets.add("com.example.framework")
            }
            uses("com.example.spi.Transport")
            provides("com.example.spi.Transport") {
                providers.add("com.example.internal.DefaultTransport")
            }
        }
    }
}
```

External requirements come from Gradle dependencies. Exports and opens without targets are unqualified; `open = true` opens the whole module.

Explicit exports customize the named package without changing other exports. To export only the packages you declare:

```kotlin
tasks.withType<com.netflix.gradle.javamodule.GenerateModuleInfo>().configureEach {
    inferExports = false
}
```

Similarly, `inferProvides = false` disables service-provider inference. Explicit provider declarations replace inferred providers for the matching service.

### Readiness

Descriptor generation runs automatically as part of compilation, using the compilation toolchain and options. If dependency conflicts, split packages or other module-path problems prevent adoption, the project stays on the classpath. See `build/reports/java-module/main.txt` for the reason. Access grants targeting `ALL-UNNAMED` must also be replaced with named recipients before adoption.

Java 8 projects receive an automatic module name without changing their compilation target. Set `java.modularity.inferModulePath = false` to disable automatic descriptor generation.

With the application plugin, `mainModule` defaults to the conventional module name. Applications use classpath execution until a compiled descriptor is available.

### Checked-in Descriptors

An existing `module-info.java` is compiled as supplied, without automatic generation. To create or refresh a checked-in descriptor from the Gradle model, run:

```sh
./gradlew updateModuleInfo
```

The task leaves the source unchanged if the project is not ready for a descriptor.

## Automatic Module Names

Project JARs and dependencies without descriptors receive `Automatic-Module-Name` using the coordinate convention above. Existing names are preserved.

Dependency changes affect only local transformed copies, never repository artifacts. Signed dependencies that need a name become unsigned copies.

## Publication Continuity

With `maven-publish`, publishing a descriptor records its name in the POM's `module.name` property. If the previous release has this marker, subsequent builds must remain module-ready rather than silently reverting to an automatic module.

Previous releases are resolved through the project's dependency-resolution repositories. Projects without Maven publishing do not check publication history.

## Java Access Conventions

The independent `com.netflix.nebula.java-access` plugin adds `javaAccess` to each Java source set. It does not require the module plugin.

```kotlin
plugins {
    java
    id("com.netflix.nebula.java-access") version "<version>"
}

sourceSets {
    main {
        javaAccess {
            exports("java.base", "jdk.internal.misc", "com.example.library")
            opens("java.base", "java.lang", "com.example.library")
            nativeAccess("com.example.library")
            finalFieldMutation("com.example.library")
        }
    }
}
```

`exports` and `opens` name the source module, package and recipient module. Native access and final-field mutation name the recipient. These supply `--add-exports`, `--add-opens`, `--enable-native-access` and `--enable-final-field-mutation`; the selected JDK must support the requested options.

Compilation receives export grants. Tests and Java execution also receive runtime grants. Application defaults carry main-source-set grants into `run` and generated start scripts.

### Dependency Requirements

Access declarations travel with libraries as requirements, not permission for consumers to grant access automatically. A consuming application must authorize the required access through its own `javaAccess` configuration or equivalent JVM arguments.

Missing authorization fails modular tests, Java execution or start-script generation, identifying the dependency and required options. Library compilation and publication do not require runtime authorization.

### Custom Tasks

Apply a source set's access declarations to additional tasks with `applyTo`:

```kotlin
val access = sourceSets.main.get().javaAccess

access.applyTo(tasks.withType<JavaExec>())
access.applyTo(tasks.withType<Test>())
access.applyTo(tasks.withType<JavaCompile>())
```

`applyTo` also accepts individual tasks, including `CreateStartScripts`, compiler options and the application extension. Declarations compose with existing arguments. When using application or start-script defaults, assign custom defaults before calling `applyTo`.
