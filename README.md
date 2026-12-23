# Gradle Java Module Plugin

Generates Java module descriptors from the Gradle project model, so dependencies do not need to be declared again in `module-info.java`.

The descriptor is included when the project is module-ready. Until then, the project stays on the classpath with a stable automatic module name.

## Features

- Module descriptors generated from existing Gradle dependency declarations
- System module requirements inferred from compiled classes, including generated sources and other JVM languages
- Automatic module names for projects that do not have a descriptor
- Named modules can use existing classpath dependencies without repackaging them
- White-box tests run in the production module, preserving package-private access
- Module access configured once for compilation, tests and applications
- Maven publication checks to prevent a released module from losing its descriptor

## Applying the Plugin

```groovy
plugins {
    id 'java-library'
    id 'com.netflix.nebula.java-module' version '0.2.0'
}
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
plugins {
    `java-library`
    id("com.netflix.nebula.java-module") version "0.2.0"
}
```

</details>

## Configuring the Plugin

### Module Names

Module names combine the project group and name. For example, `com.example:library` becomes `com.example.library`, and `com.netflix.spectator:spectator-ext-jvm` becomes `com.netflix.spectator.ext.jvm`.

Without a group, the project name is used: `demo-app` becomes `demo.app`, and `app` stays `app`. A module name can be a single Java identifier.

### Module Dependencies

Direct dependencies with a descriptor or `Automatic-Module-Name` become module requirements:

| Dependency declaration | Generated requirement |
| --- | --- |
| `implementation` | `requires` |
| `api` | `requires transitive` |
| `compileOnly` | `requires static` |
| `compileOnlyApi` | `requires static transitive` |

The `java` plugin provides `implementation`, `compileOnly` and `runtimeOnly`; `java-library` adds `api` and `compileOnlyApi`. Named runtime-only dependencies are validated and included in runtime module roots, without adding requirements to the descriptor.

Other dependencies stay on the classpath. When the classpath is nonempty, the plugin supplies read grants so named modules can use them, without requiring those dependencies to become modules first. Split packages among named dependencies still prevent descriptor generation.

System module requirements are inferred from the project's compiled classes. Use `requires` to add a requirement or configure its modifiers:

```groovy
java {
    modularity {
        descriptor {
            requires('java.sql')
            requires('java.compiler') {
                staticPhase = true
                transitive = true
            }
        }
    }
}
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
java {
    modularity {
        descriptor {
            requires("java.sql")
            requires("java.compiler") {
                staticPhase = true
                transitive = true
            }
        }
    }
}
```

</details>

### Exported Packages

All compiled packages are exported by default. Declaring exports limits them to the specified packages:

```groovy
java {
    modularity {
        descriptor {
            exports('com.example.api')
            exports('com.example.spi') {
                to('com.example.framework')
            }
        }
    }
}
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
java {
    modularity {
        descriptor {
            exports("com.example.api")
            exports("com.example.spi") {
                to("com.example.framework")
            }
        }
    }
}
```

</details>

To export no packages, use `exportsNone()`. It cannot be combined with declared `exports`:

```groovy
java {
    modularity {
        descriptor {
            exportsNone()
        }
    }
}
```

The Kotlin DSL is identical. The module stays `open` unless `opens` are declared, so its packages remain reflectively accessible.

### Reflection

Generated descriptors use `open module` by default, preserving reflective access to all packages when moving off the classpath. Limiting `exports` does not restrict this reflective access.

Declare package-specific `opens` to replace whole-module openness with access to selected packages and recipients:

```groovy
java {
    modularity {
        descriptor {
            opens('com.example.internal') {
                to('com.example.framework')
            }
        }
    }
}
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
java {
    modularity {
        descriptor {
            opens("com.example.internal") {
                to("com.example.framework")
            }
        }
    }
}
```

</details>

Omit `to(...)` to open the specified package to all modules. Set `open = false` in the descriptor block to disable whole-module openness without declaring individual `opens`.

### Services

Service providers are included automatically from `META-INF/services`. Use `provides` to add providers alongside those in the service files.

Declare services the project loads with `uses`, including services loaded through reflection or helper libraries:

```groovy
java {
    modularity {
        descriptor {
            uses('com.example.spi.Transport')
            provides('com.example.spi.Transport') {
                providers.add('com.example.internal.DefaultTransport')
            }
        }
    }
}
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
java {
    modularity {
        descriptor {
            uses("com.example.spi.Transport")
            provides("com.example.spi.Transport") {
                providers.add("com.example.internal.DefaultTransport")
            }
        }
    }
}
```

</details>

### Checked-in Descriptors

Projects with an existing `module-info.java` compile it as supplied. To create or update a checked-in descriptor from the Gradle configuration:

```sh
./gradlew updateModuleInfo
```

The project's sources, including an existing descriptor, must compile before updating. If compilation or module generation fails, the descriptor is left unchanged.

### Tests

Tests run in the same module as the production classes, preserving package-private access. The module is open for reflection during testing, and test-only dependencies stay on the classpath. The published descriptor is unchanged.

This applies to the default test suite and additional JVM test suites that consume the project's outputs. Tests continue on the classpath when the production module is not ready.

## Migrating to Modules

Sources compile normally first. The plugin then uses the compiled classes to infer the descriptor and checks that the project's named dependencies can be used together on both the compile and runtime module paths.

When the project is ready, the generated descriptor is compiled and included in the project's outputs and JAR. Downstream projects, tests and applications can then use it as a module. If it is not ready, no descriptor is included and the build continues on the classpath. Once the blockers are resolved, a later build includes the descriptor automatically.

Missing required modules, split packages among named dependencies, conflicting module names and access options targeting `ALL-UNNAMED` prevent descriptor generation. See `build/reports/java-module/main.txt` for the reason. A project that has already published a descriptor must remain modular; see [Maven Publishing](#maven-publishing).

Java 8 projects use automatic module names and continue compiling for Java 8.

To keep a project on the classpath:

```groovy
java {
    modularity.inferModulePath = false
}
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
java {
    modularity.inferModulePath = false
}
```

</details>

With the application plugin, `mainModule` defaults to the generated module name. `run` and generated start scripts use the classpath until a compiled descriptor is available.

### Module Arguments

The plugin configures arguments for each task using that task's classpath and module path:

- `--add-modules` makes modules on the module path available, including runtime dependencies that automatic modules cannot declare.
- `--add-reads=<module>=ALL-UNNAMED` lets explicit modules use dependencies that remain on the classpath. These grants are omitted when the classpath is empty.

These arguments are supplied to modular Java compilation, tests and Java execution, and included in generated start scripts. They honor the task's `modularity.inferModulePath` setting and do not change the descriptor. Existing compiler and JVM arguments are retained.

Access to encapsulated packages, native code and final-field mutation is configured separately with [Module Access](#module-access).

## Automatic Module Names

The plugin adds `Automatic-Module-Name` to project JARs using the group and name convention above. Existing module names are preserved.

When a dependency's descriptor requires a filename-derived module name, the plugin adds that name to the corresponding dependency JAR so Gradle puts it on the module path. Other unnamed dependencies stay on the classpath.

Use `automaticModuleNames` to correct dependency JARs for selected versions:

```groovy
java {
    modularity {
        automaticModuleNames {
            add('example:legacy-library:[1.0,2.0)')
            strip('example:split-library:[1.0,2.0)')
        }
    }
}
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
java {
    modularity {
        automaticModuleNames {
            add("example:legacy-library:[1.0,2.0)")
            strip("example:split-library:[1.0,2.0)")
        }
    }
}
```

</details>

Declarations use Gradle's `group:name:version` notation with an exact version, range or dynamic selector such as `1.+`.

`add` records the JDK's filename-derived automatic module name in the manifest, allowing Gradle to put the dependency on the module path. An existing automatic module name is preserved. `strip` removes the name so the dependency stays on the classpath, taking precedence over inferred names.

JARs containing explicit module descriptors are always unchanged, including multi-release JARs. Changing a manifest removes cryptographic signatures; other manifest sections, classes and resources are preserved, and the original dependency JAR is not modified.

These rules apply to regular dependency variants. Gradle's explicit classifier selections bypass the variant metadata used to select these corrections.

If Gradle starts module-name analysis before a project dependency's JAR has been built, add its producer dependencies to the affected task:

```groovy
tasks.named('compileJava',
    java.modularity.automaticModuleNames.configureTask(configurations.compileClasspath))
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
tasks.named("compileJava",
    java.modularity.automaticModuleNames.configureTask(configurations.compileClasspath.get()))
```

</details>

## Maven Publishing

When publishing a module with `maven-publish`, the plugin records its name in the POM's `module.name` property. Later builds check the previous release using the project's dependency-resolution repositories. Once a release includes a descriptor, later builds fail if one can no longer be generated.

## Module Access

Declare the access a source set needs once with `javaAccess`, rather than repeating compiler, test and application arguments:

```groovy
sourceSets {
    main {
        javaAccess {
            exports('java.base', 'jdk.internal.misc', 'com.example.library')
            opens('java.base', 'java.lang', 'com.example.library')
            nativeAccess('com.example.library')
            finalFieldMutation('com.example.library')
        }
    }
}
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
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

</details>

`exports` and `opens` name the source module, package and recipient module. Native access and final-field mutation name the recipient.

| Declaration | Java compilation | Runtime |
| --- | --- | --- |
| `exports` | `--add-exports` | `--add-exports` |
| `opens` | | `--add-opens` |
| `nativeAccess` | | `--enable-native-access` |
| `finalFieldMutation` | | `--enable-final-field-mutation` |

A source set's Java compilation receives its compiler arguments. Within the project, Java compilation, tests and Java execution consuming that source set's outputs also receive the appropriate arguments. For example, tests combine access declared by `main` and `test`, while a `JavaExec` task consuming `main` receives `main`'s runtime arguments. The main source set's runtime arguments also become application defaults, covering `run` and generated start scripts. Use a JDK that supports the requested options.

Published libraries carry these declarations as access requirements; they do not automatically grant access in consuming applications. Applications must grant that access through their own `javaAccess` declarations or equivalent JVM arguments. For modules on the task's module path, missing access fails modular tests, Java execution or start-script generation, with an error identifying the dependency and required options.

### Additional Tasks

Use `configureAccess` to apply a source set's declarations explicitly, including to custom tasks that do not consume its outputs:

```groovy
def access = sourceSets.main.javaAccess

tasks.withType(JavaExec).configureEach(access.configureAccess)
tasks.withType(Test).configureEach(access.configureAccess)
tasks.withType(JavaCompile).configureEach(access.configureAccess)
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
val access = sourceSets.main.get().javaAccess

tasks.withType<JavaExec>().configureEach(access.configureAccess)
tasks.withType<Test>().configureEach(access.configureAccess)
tasks.withType<JavaCompile>().configureEach(access.configureAccess)
```

</details>

`configureAccess` also supports `CreateStartScripts`. Existing arguments are retained; assign custom start-script defaults before applying the access action.

Configure module roots and classpath read grants through `java.modularity`:

```groovy
tasks.withType(JavaExec).configureEach(java.modularity.configureArguments)
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
tasks.withType<JavaExec>().configureEach(java.modularity.configureArguments)
```

</details>

`configureArguments` supports `JavaCompile`, `JavaExec`, `Test` and `CreateStartScripts`. The plugin already applies it to those task types; applying it again does not duplicate the arguments.

When launching without Gradle or the generated start scripts, supply the equivalent module and access arguments yourself; they are not stored in the module descriptor.
