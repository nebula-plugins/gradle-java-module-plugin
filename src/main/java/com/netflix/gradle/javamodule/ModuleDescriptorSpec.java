/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.netflix.gradle.javamodule;

import java.util.Set;
import javax.inject.Inject;
import org.gradle.api.Action;
import org.gradle.api.Named;
import org.gradle.api.NamedDomainObjectContainer;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.SetProperty;

public abstract class ModuleDescriptorSpec {
    private final NamedDomainObjectContainer<Requires> requires;
    private final NamedDomainObjectContainer<PackageDirective> exports;
    private final NamedDomainObjectContainer<PackageDirective> opens;
    private final NamedDomainObjectContainer<Provides> provides;

    @Inject
    public ModuleDescriptorSpec(ObjectFactory objects) {
        requires = objects.domainObjectContainer(Requires.class, name -> objects.newInstance(Requires.class, name));
        exports = objects.domainObjectContainer(PackageDirective.class, name -> objects.newInstance(PackageDirective.class, name));
        opens = objects.domainObjectContainer(PackageDirective.class, name -> objects.newInstance(PackageDirective.class, name));
        provides = objects.domainObjectContainer(Provides.class, name -> objects.newInstance(Provides.class, name));
        getUses().convention(Set.of());
        getExportsNone().convention(false);
    }

    /**
     * When unset, generation opens the whole module unless package-level opens are declared.
     */
    public abstract Property<Boolean> getOpen();

    public abstract SetProperty<String> getUses();

    /**
     * When true, the generated descriptor exports no packages instead of exporting every package.
     * Cannot be combined with declared exports.
     */
    public abstract Property<Boolean> getExportsNone();

    public NamedDomainObjectContainer<Requires> getRequires() {
        return requires;
    }

    public NamedDomainObjectContainer<PackageDirective> getExports() {
        return exports;
    }

    public NamedDomainObjectContainer<PackageDirective> getOpens() {
        return opens;
    }

    public NamedDomainObjectContainer<Provides> getProvides() {
        return provides;
    }

    public Requires requires(String moduleName) {
        return requires.maybeCreate(moduleName);
    }

    public void requires(String moduleName, Action<? super Requires> action) {
        action.execute(requires(moduleName));
    }

    public PackageDirective exports(String packageName) {
        return exports.maybeCreate(packageName);
    }

    public void exports(String packageName, Action<? super PackageDirective> action) {
        action.execute(exports(packageName));
    }

    public void exportsNone() {
        getExportsNone().set(true);
    }

    public PackageDirective opens(String packageName) {
        return opens.maybeCreate(packageName);
    }

    public void opens(String packageName, Action<? super PackageDirective> action) {
        action.execute(opens(packageName));
    }

    public void uses(String... serviceNames) {
        getUses().addAll(serviceNames);
    }

    public Provides provides(String serviceName) {
        return provides.maybeCreate(serviceName);
    }

    public void provides(String serviceName, Action<? super Provides> action) {
        action.execute(provides(serviceName));
    }

    public abstract static class Requires implements Named {
        private final String name;

        @Inject
        public Requires(String name) {
            this.name = name;
            getTransitive().convention(false);
            getStaticPhase().convention(false);
        }

        @Override
        public String getName() {
            return name;
        }

        public abstract Property<Boolean> getTransitive();

        public abstract Property<Boolean> getStaticPhase();
    }

    public abstract static class PackageDirective implements Named {
        private final String name;

        @Inject
        public PackageDirective(String name) {
            this.name = name;
            getTargets().convention(Set.of());
        }

        @Override
        public String getName() {
            return name;
        }

        public abstract SetProperty<String> getTargets();

        public void to(String... moduleNames) {
            getTargets().addAll(moduleNames);
        }
    }

    public abstract static class Provides implements Named {
        private final String name;

        @Inject
        public Provides(String name) {
            this.name = name;
            getProviders().convention(Set.of());
        }

        @Override
        public String getName() {
            return name;
        }

        public abstract SetProperty<String> getProviders();
    }
}
