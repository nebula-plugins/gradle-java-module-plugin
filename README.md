# Gradle Java Module Plugin

Adopt Java modules using the existing Gradle project model, without maintaining `module-info.java` by hand.

Generated descriptors participate in normal compilation, so the project is compiled with the same module contract that consumers receive. Projects that are not ready retain classpath compilation and a stable automatic module name.

This plugin is under development and has not been released.

## Features

- [Module descriptors](#module-descriptors) derived from Gradle dependencies, source packages and service-provider resources.
- [Automatic module names](#automatic-module-names) for projects and dependencies that do not have a descriptor.
- [Publication continuity](#publication-continuity) to prevent released explicit modules from silently reverting to automatic modules.
- [Java access conventions](#java-access-conventions) to declare access once and propagate it to compilation, tests and applications.

## Applying the Plugin

Apply `com.netflix.nebula.java-module` alongside a Java plugin in each participating project. The examples use Kotlin DSL and assume the plugin version is supplied through plugin management. Groovy DSL is also supported.

```kotlin
plugins {
    `java-library`
    id("com.netflix.nebula.java-module")
}

group = "com.example"
```

Neither plugin in this project applies the Java plugin or configures other projects automatically.

## Module Descriptors

The plugin generates a descriptor for the main Java source set using these conventions:

- The module name comes from the project group and name. For example, `com.example:library` becomes `com.example.library`, and `com.netflix.spectator:spectator-ext-jvm` becomes `com.netflix.spectator.ext.jvm`.
- Direct Gradle dependencies become `requires` directives, with modifiers derived from their API and runtime roles.
- All source packages are exported by default.
- `META-INF/services` resources supply `provides` directives.
- System-module requirements and service uses are declared explicitly; the plugin does not infer them from source usage.

| Dependency declaration | Generated requirement |
| --- | --- |
| `implementation` | `requires` |
| `api` | `requires transitive` |
| `compileOnly` | `requires static` |
| `compileOnlyApi` | `requires static transitive` |

Requirements use the dependencies Gradle actually selects, including conflict resolution and substitution. Transitive-only dependencies and constraints do not become direct requirements.

### Configuring the Descriptor

Use `java.modularity.descriptor` for declarations beyond the defaults:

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

Explicit `requires` declarations are for system modules. Declare external libraries as Gradle dependencies, not a second time in the descriptor.

Exports and opens without targets are unqualified. Repeated declarations configure the same entry. `staticPhase` represents `requires static`; `open = true` makes the whole module open.

By default, adding an explicit export changes only that package's targets; other packages remain exported. To export only the declared packages, disable export inference:

```kotlin
tasks.withType<com.netflix.gradle.javamodule.GenerateModuleInfo>().configureEach {
    inferExports = false
}
```

Similarly, `inferProvides = false` disables service-provider inference. Explicit provider declarations replace inferred providers for the matching service. Both settings apply to generation and explicit updates.

### Readiness and Compilation

Before exposing a generated descriptor to `compileJava`, the plugin checks the incoming module path for unnamed entries, duplicate module names, split packages and invalid module relationships. It uses the main compilation's toolchain and effective compiler options, including `--release`.

If the checks pass, normal compilation compiles the descriptor with the project sources. Standard project dependencies, JARs and sources JARs carry the result without additional packaging configuration. Normal compilation remains responsible for source legality.

If the checks fail, the plugin withholds the generated descriptor and reports advice through Gradle's Problems API. The project can continue compiling on the classpath. The readiness report is written to `build/reports/java-module/main.txt`; stale generated descriptors are removed without requiring a clean.

Access grants targeting `ALL-UNNAMED` also prevent adoption when found in the main compiler arguments, main-source-set `javaAccess` declarations or modular application defaults. Replace these with explicit module recipients before adopting an explicit descriptor. Arbitrary task-specific JVM arguments are not scanned automatically.

Generated descriptors require a Java 9 or newer compiler and source/release level. Java 8 projects retain classpath compilation and receive `Automatic-Module-Name`; the plugin does not generate multi-release descriptors.

Set `java.modularity.inferModulePath = false` to disable automatic descriptor generation. Automatic naming remains enabled. With the application plugin, `mainModule` defaults to the conventional module name; `run` and start scripts use classpath execution while the project's compiled descriptor is absent.

### Working with Checked-in Descriptors

An existing `module-info.java` in a Java source root owns normal compilation. The plugin does not replace it or run generation automatically.

Two tasks support inspecting and maintaining descriptors:

```sh
./gradlew generateModuleInfo
./gradlew updateModuleInfo
```

- `generateModuleInfo` retains the candidate at `build/module-info/main/module-info.java` and emits ready source under `build/generated/sources/module-info/main`. It can be run manually alongside a checked-in descriptor without changing it.
- `updateModuleInfo` updates the checked-in descriptor, or creates one in the first Java source directory. It runs only when explicitly requested and leaves the source untouched if readiness fails. Configure its `descriptorSourceFile` for another destination.

Generation is lenient by default. Set the generation task's `failOnUnready` property to `true` to require a descriptor. Updates require readiness by default.

## Automatic Module Names

The main JAR receives an `Automatic-Module-Name` derived from the project coordinates, including when no descriptor is generated. Existing manifest names are preserved. An explicit descriptor takes precedence over the manifest name.

A dependency transform supplies missing names on Java source-set compile and runtime classpaths, including tests. Existing descriptors and automatic names are preserved, and repository artifacts are never modified. Signed JARs that need a name become unsigned transformed copies: signature files and manifest digests are removed while unrelated manifest attributes and sections are retained.

Dependency names follow the same coordinate convention as project names. Coordinate discovery recognizes Gradle's module cache and the standard `.m2/repository` layout because Gradle does not expose coordinates to transforms ([Gradle #11831](https://github.com/gradle/gradle/issues/11831)). JARs outside those layouts must already have a descriptor or `Automatic-Module-Name` to pass readiness checks.

## Publication Continuity

When `maven-publish` publishes the main JAR with an explicit descriptor, the plugin records its module name in the POM's `module.name` property. An automatic module name alone does not produce this marker.

During descriptor generation, the plugin resolves the previous release's POM through the project's existing dependency-resolution repositories. If that release has a module marker, readiness becomes required: the build fails rather than publishing a release that silently drops its descriptor. The marker enforces continued explicit-module adoption, not module-name equality.

No previous release or no marker leaves generation lenient. Repository and malformed-metadata failures are not treated as missing publications. Projects without Maven publishing perform no publication-history lookup.

## Java Access Conventions

The independent `com.netflix.nebula.java-access` plugin adds a `javaAccess` extension to each Java source set. It can be used with or without descriptor generation.

```kotlin
plugins {
    java
    id("com.netflix.nebula.java-access")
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

Package grants name the source module, package and recipient module. Native-access and final-field-mutation grants name the recipient. These declarations supply the corresponding `--add-exports`, `--add-opens`, `--enable-native-access` and `--enable-final-field-mutation` options; they do not change the module descriptor.

Compilation receives export grants. Tests and Java execution also receive the runtime grants. Application defaults carry main-source-set grants into `run` and generated start scripts. The selected JDK must support the requested options; recipients are never rewritten automatically.

### Requirements and Authorization

Access metadata travels with source-set resources and JARs as `META-INF/com.netflix.module.ModuleRuntimeAccess.properties`.

- In the current project's outputs, it represents access authorized by that project.
- In a dependency, including another project in the same build, it states required access. Consuming a dependency does not automatically authorize its requirements.

Before modular tests, Java execution or start-script generation, the plugin checks requirements for modules on the task's module path. Missing authorization fails the task with the declaring artifacts and required options. Declare the grants in the consuming project's `javaAccess` configuration, or supply equivalent task arguments.

Library compilation and publication do not require application-level runtime authorization.

### Custom Tasks

Use `applyTo` to apply a source set's access specification to additional tasks:

```kotlin
val access = sourceSets.main.get().javaAccess

access.applyTo(tasks.withType<JavaExec>())
access.applyTo(tasks.withType<Test>())
access.applyTo(tasks.withType<JavaCompile>())
```

Task collections are configured lazily. Multiple specifications compose, existing arguments are preserved, and duplicate grants are merged. Applying a specification does not schedule its source set's compilation or resource generation.

`applyTo` also accepts individual `JavaCompile`, `Test`, `JavaExec` and `CreateStartScripts` tasks, compiler options, and the application extension. For application or start-script defaults, apply the specification after assigning custom defaults: a later assignment replaces the contribution.

## Compatibility and Development

The plugin targets Java 17; compilation toolchains are independent. Descriptor generation requires Java 9 or newer, while Java 8 targets receive automatic module names.

Tests run with Gradle 9.6.1, strict configuration-cache checks and Isolated Projects. Broader Gradle compatibility has not been established.

Build with the wrapper and a Java 21 toolchain:

```sh
./gradlew build
```

Set `JDK_VERSION_FOR_TESTS` to select the test JVM. See the [implementation plan](IMPLEMENTATION-PLAN.md) for internal conventions and implementation details.
