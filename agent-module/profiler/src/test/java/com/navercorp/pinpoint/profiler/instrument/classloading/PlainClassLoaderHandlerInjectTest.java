/*
 * Copyright 2026 NAVER Corp.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.navercorp.pinpoint.profiler.instrument.classloading;

import com.navercorp.pinpoint.common.util.IOUtils;
import com.navercorp.pinpoint.profiler.instrument.classloading.fixture.FixtureApi;
import com.navercorp.pinpoint.profiler.instrument.classloading.fixture.FixtureBase;
import com.navercorp.pinpoint.profiler.instrument.classloading.fixture.FixtureBroken;
import com.navercorp.pinpoint.profiler.instrument.classloading.fixture.FixtureHelper;
import com.navercorp.pinpoint.profiler.instrument.classloading.fixture.FixtureImpl;
import com.navercorp.pinpoint.profiler.instrument.classloading.fixture.FixtureOrphan;
import com.navercorp.pinpoint.profiler.instrument.classloading.fixture.required.FixtureRequired;
import com.navercorp.pinpoint.profiler.plugin.JarPlugin;
import com.navercorp.pinpoint.profiler.plugin.Plugin;
import com.navercorp.pinpoint.profiler.plugin.PluginConfig;
import com.navercorp.pinpoint.profiler.plugin.PluginJar;
import com.navercorp.pinpoint.profiler.plugin.PluginPackageClassRequirementFilter;
import com.navercorp.pinpoint.profiler.plugin.PluginPackageFilter;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

/**
 * Defines the classes of a plugin jar into a class loader that is not a URLClassLoader.
 * The plugin jar is built from the fixture classes. The target class loader does not see them.
 *
 * @author jaehong.kim
 */
public class PlainClassLoaderHandlerInjectTest {

    private static final String PLUGIN_PACKAGE = FixtureImpl.class.getPackage().getName();
    private static final String REQUIRED_PACKAGE = FixtureRequired.class.getPackage().getName();

    private static final Class<?>[] BASIC_CLASSES = {FixtureApi.class, FixtureBase.class, FixtureHelper.class, FixtureImpl.class};

    private final DefineClass defineClass = DefineClassFactory.getDefineClass();

    @Test
    public void injectClass() throws Exception {
        ClassInjector injector = newInjector(newPluginJar(BASIC_CLASSES));
        ClassLoader classLoader = new TargetClassLoader();

        Class<?> implClass = injector.injectClass(classLoader, FixtureImpl.class.getName());

        Assertions.assertSame(classLoader, implClass.getClassLoader());
        Assertions.assertNotSame(FixtureImpl.class, implClass);
        // the class loader finds the defined class
        Assertions.assertSame(implClass, classLoader.loadClass(FixtureImpl.class.getName()));
        // the super class, the interface and the class used in the method are resolved in the class loader
        Assertions.assertEquals("base-helper", call(implClass));
        Assertions.assertSame(classLoader, implClass.getSuperclass().getClassLoader());
        Assertions.assertSame(classLoader, implClass.getInterfaces()[0].getClassLoader());
    }

    @Test
    public void injectClass_again() throws Exception {
        ClassInjector injector = newInjector(newPluginJar(BASIC_CLASSES));
        ClassLoader classLoader = new TargetClassLoader();
        ClassLoader other = new TargetClassLoader();

        Class<?> implClass = injector.injectClass(classLoader, FixtureImpl.class.getName());
        Class<?> helperClass = injector.injectClass(classLoader, FixtureHelper.class.getName());
        Class<?> otherImplClass = injector.injectClass(other, FixtureImpl.class.getName());

        // defined once for a class loader
        Assertions.assertSame(implClass, injector.injectClass(classLoader, FixtureImpl.class.getName()));
        Assertions.assertSame(classLoader, helperClass.getClassLoader());
        // defined for each class loader
        Assertions.assertSame(other, otherImplClass.getClassLoader());
        Assertions.assertNotSame(implClass, otherImplClass);
        Assertions.assertEquals("base-helper", call(otherImplClass));
    }

    @Test
    public void injectClass_requirement() throws Exception {
        File pluginJar = newPluginJar(FixtureApi.class, FixtureBase.class, FixtureHelper.class, FixtureImpl.class, FixtureRequired.class);
        // the classes of the package are defined only if the class loader has the required class
        List<String> requirements = Collections.singletonList(REQUIRED_PACKAGE + ":not.exist.RequiredClass");
        ClassInjector injector = newInjector(pluginJar, requirements);
        ClassLoader classLoader = new TargetClassLoader();

        Class<?> implClass = injector.injectClass(classLoader, FixtureImpl.class.getName());

        Assertions.assertEquals("base-helper", call(implClass));
        Assertions.assertThrows(ClassNotFoundException.class, () -> {
            classLoader.loadClass(FixtureRequired.class.getName());
        });
    }

    @Test
    public void injectClass_defineFailure() throws Exception {
        // FixtureBroken cannot be defined. Its super class is not visible to the class loader.
        File pluginJar = newPluginJar(FixtureApi.class, FixtureBase.class, FixtureBroken.class, FixtureHelper.class, FixtureImpl.class);
        ClassInjector injector = newInjector(pluginJar);
        ClassLoader classLoader = new TargetClassLoader();

        Class<?> implClass = injector.injectClass(classLoader, FixtureImpl.class.getName());

        // the other classes of the plugin jar are defined
        Assertions.assertSame(classLoader, implClass.getClassLoader());
        Assertions.assertEquals("base-helper", call(implClass));
        Assertions.assertSame(classLoader, classLoader.loadClass(FixtureHelper.class.getName()).getClassLoader());
        Assertions.assertThrows(ClassNotFoundException.class, () -> {
            classLoader.loadClass(FixtureBroken.class.getName());
        });
    }

    @Test
    public void injectClass_superClassNotInPluginJar() throws Exception {
        // FixtureOmittedBase, the super class of FixtureOrphan, is in the plugin package but not in the plugin jar
        File pluginJar = newPluginJar(FixtureApi.class, FixtureBase.class, FixtureHelper.class, FixtureImpl.class, FixtureOrphan.class);
        ClassInjector injector = newInjector(pluginJar);
        ClassLoader classLoader = new TargetClassLoader();

        Class<?> implClass = injector.injectClass(classLoader, FixtureImpl.class.getName());

        Assertions.assertEquals("base-helper", call(implClass));
        Assertions.assertThrows(ClassNotFoundException.class, () -> {
            classLoader.loadClass(FixtureOrphan.class.getName());
        });
    }

    @Test
    public void getResourceAsStream() throws Exception {
        ClassInjector injector = newInjector(newPluginJar(BASIC_CLASSES));
        ClassLoader classLoader = new TargetClassLoader();
        String internalName = FixtureImpl.class.getName().replace('.', '/') + ".class";

        // the resource is read before a class is injected
        try (InputStream stream = injector.getResourceAsStream(classLoader, internalName)) {
            Assertions.assertNotNull(stream);
            Assertions.assertArrayEquals(readClass(FixtureImpl.class), IOUtils.toByteArray(stream));
        }
        // the classes of the plugin jar are defined by the resource access
        Class<?> implClass = classLoader.loadClass(FixtureImpl.class.getName());
        Assertions.assertSame(implClass, injector.injectClass(classLoader, FixtureImpl.class.getName()));
        Assertions.assertEquals("base-helper", call(implClass));
    }

    @Test
    public void classLoaderIsCollected() throws Exception {
        ClassInjector injector = newInjector(newPluginJar(BASIC_CLASSES));

        WeakReference<ClassLoader> reference = injectAndRelease(injector);

        // the cache of the handler must not keep the class loader alive
        for (int i = 0; i < 100 && reference.get() != null; i++) {
            System.gc();
            Thread.sleep(50);
        }
        Assertions.assertNull(reference.get());
    }

    private WeakReference<ClassLoader> injectAndRelease(ClassInjector injector) throws Exception {
        ClassLoader classLoader = new TargetClassLoader();
        Class<?> implClass = injector.injectClass(classLoader, FixtureImpl.class.getName());
        Assertions.assertSame(classLoader, implClass.getClassLoader());
        return new WeakReference<>(classLoader);
    }

    private String call(Class<?> implClass) throws Exception {
        Object impl = implClass.getDeclaredConstructor().newInstance();
        Method call = implClass.getMethod("call");
        return (String) call.invoke(impl);
    }

    private ClassInjector newInjector(File pluginJarFile) {
        return newInjector(pluginJarFile, Collections.emptyList());
    }

    private ClassInjector newInjector(File pluginJarFile, List<String> requirements) {
        PluginJar pluginJar = PluginJar.fromFilePath(pluginJarFile.toPath());
        Plugin<?> plugin = new JarPlugin<>(pluginJar, Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        PluginPackageFilter packageFilter = new PluginPackageFilter(Collections.singletonList(PLUGIN_PACKAGE));
        PluginPackageClassRequirementFilter requirementFilter = new PluginPackageClassRequirementFilter(requirements);
        PluginConfig pluginConfig = new PluginConfig(plugin, packageFilter, requirementFilter);
        return new PlainClassLoaderHandler(defineClass, pluginConfig);
    }

    private File newPluginJar(Class<?>... classes) throws IOException {
        File pluginJar = newTempJar();
        try (JarOutputStream jar = newJarOutputStream(pluginJar)) {
            for (Class<?> clazz : Arrays.asList(classes)) {
                addClass(jar, clazz);
            }
        }
        return pluginJar;
    }

    // The plugin jar stays open in the handler, so it is deleted on exit.
    private File newTempJar() throws IOException {
        File file = File.createTempFile("plugin", ".jar");
        file.deleteOnExit();
        return file;
    }

    private JarOutputStream newJarOutputStream(File file) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        OutputStream out = Files.newOutputStream(file.toPath());
        return new JarOutputStream(out, manifest);
    }

    private void addClass(JarOutputStream jar, Class<?> clazz) throws IOException {
        addEntry(jar, clazz.getName().replace('.', '/') + ".class", readClass(clazz));
    }

    private void addEntry(JarOutputStream jar, String name, byte[] bytes) throws IOException {
        jar.putNextEntry(new JarEntry(name));
        jar.write(bytes);
        jar.closeEntry();
    }

    private byte[] readClass(Class<?> clazz) throws IOException {
        String name = clazz.getName().replace('.', '/') + ".class";
        try (InputStream in = clazz.getClassLoader().getResourceAsStream(name)) {
            return IOUtils.toByteArray(in);
        }
    }

    /**
     * Not a URLClassLoader. Its parent is the bootstrap class loader, so the fixture classes are not visible.
     */
    private static class TargetClassLoader extends ClassLoader {
        private TargetClassLoader() {
            super(null);
        }
    }
}
