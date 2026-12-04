package com.github.seregamorph.testdistribution.maven;

import com.github.seregamorph.testdistribution.DistributionProvider;
import com.github.seregamorph.testdistribution.SimpleDistributionProvider;
import com.github.seregamorph.testdistribution.TestDistributionParameters;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.surefire.util.DirectoryScanner;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.apache.maven.surefire.api.testset.TestListResolver;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;

/**
 * This goal splits module test classes according to chosen {@link DistributionProvider} and writes the distribution
 * to the JSON file in the build directory.
 *
 * @author Sergey Chernov
 */
@Mojo(
        name = "split",
        requiresDependencyResolution = ResolutionScope.TEST,
        defaultPhase = LifecyclePhase.PROCESS_TEST_CLASSES,
        threadSafe = true)
public class SplitMojo extends AbstractMojo {

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(defaultValue = "${project.build.directory}")
    private File buildDir;

    @Parameter(defaultValue = "${project.build.outputDirectory}")
    private File classesDirectory;

    @Parameter(defaultValue = "${project.build.testOutputDirectory}")
    private File testClassesDirectory;

    @Parameter(property = "testDistribution.split.skip")
    private boolean skip = false;

    @Parameter(property = "testDistribution.includes")
    private List<String> includes;

    @Parameter(property = "testDistribution.excludes")
    private List<String> excludes;

    @Parameter(property = "testDistribution.initialSort")
    private boolean initialSort = true;

    @Parameter(property = "testDistribution.distributionProvider")
    private String distributionProvider = SimpleDistributionProvider.class.getName();

    @Parameter(property = "testDistribution.testGroupName")
    private String testGroupName;

    @Parameter(property = "testDistribution.numGroups")
    private int numGroups;

    @Parameter(property = "testDistribution.minGroupSize")
    private int minGroupSize = 32;

    @Parameter(property = "testDistribution.shiftOffset")
    private int shiftOffset = 0;

    /**
     * Exclude abstract classes and interfaces matching the includes pattern (e.g. {@code AbstractServiceTest} base
     * classes) from the distribution. Such classes are never executed by surefire/failsafe, but if they are present in
     * a group, the group is not empty and a forked JVM is started just to run nothing.
     */
    @Parameter(property = "testDistribution.excludeAbstractClasses")
    private boolean excludeAbstractClasses = true;

    @Override
    public void execute() throws MojoExecutionException {
        if (skip) {
            getLog().info("Skipping test classes distribution");
            return;
        }

        if (!(Arrays.asList("jar", "maven-plugin")).contains(project.getPackaging())) {
            getLog().info("Skipping distribution split for " + project.getPackaging() + " packaging");
            return;
        }

        if (testGroupName == null || testGroupName.isEmpty()) {
            throw new MojoExecutionException("Plugin configuration should declare `testGroupName` parameter");
        }

        if (includes == null || includes.isEmpty()) {
            throw new MojoExecutionException("Plugin configuration should declare `includes` parameter with class name filtering");
        }

        if (numGroups <= 0) {
            throw new MojoExecutionException("Plugin configuration should declare `numGroups` parameter with value greater than 0");
        }

        if (!buildDir.exists()) {
            getLog().info("Creating build directory " + buildDir);
            buildDir.mkdir();
        }

        getLog().info("Distributing test classes from " + testClassesDirectory + ", includes " + includes
                + (excludes.isEmpty() ? "" : ", excludes " + excludes) + " to " + numGroups + " groups");

        List<String> testClassNames = new ArrayList<>(scanTestClassesDirectory());
        Collection<URL> urls = getClasspathUrls();
        if (testClassNames.isEmpty()) {
            getLog().info("No matching test classes found in " + testClassesDirectory);
        }
        if (initialSort) {
            Collections.sort(testClassNames);
        }
        TestDistributionParameters parameters = new TestDistributionParameters(numGroups, getModuleName(),
                project.getBasedir(), minGroupSize, shiftOffset);
        List<List<String>> testClassesGroups = splitTestClasses(urls, testClassNames, parameters);
        List<TestGroupEntity> testGroups = new ArrayList<>();
        for (int i = 0; i < testClassesGroups.size(); i++) {
            List<String> testClasses = testClassesGroups.get(i);
            String groupName = testGroupName + "-" + (i + 1);
            if (!testClasses.isEmpty()) {
                getLog().info("Test group " + groupName + ": " + Utils.getSimpleClassNames(testClasses));
            }
            testGroups.add(new TestGroupEntity()
                    .setName(groupName)
                    .setTestClasses(testClasses));
        }
        TestDistributionEntity entity = new TestDistributionEntity()
                .setModuleName(getModuleName())
                .setDistributionProvider(distributionProvider)
                .setNumGroups(numGroups)
                .setGroups(testGroups);

        File testDistributionFile = new File(buildDir, "test-distribution-" + testGroupName + ".json");
        JsonUtils.writeEntity(testDistributionFile, entity);
    }

    private List<List<String>> splitTestClasses(
        Collection<URL> urls,
        List<String> testClasses,
        TestDistributionParameters parameters
    ) throws MojoExecutionException {
        // todo support fork option
        ClassLoader originalClassLoader = Thread.currentThread().getContextClassLoader();
        ClassLoader pluginClassLoader = SplitMojo.class.getClassLoader();
        try (URLClassLoader classLoader = new URLClassLoader(urls.toArray(new URL[0]), pluginClassLoader)) {
            Thread.currentThread().setContextClassLoader(classLoader);
            Class<? extends DistributionProvider> distributionProviderClass = classLoader.loadClass(distributionProvider)
                .asSubclass(DistributionProvider.class);

            DistributionProvider distributionProvider = distributionProviderClass.getConstructor().newInstance();
            return splitAndVerify(testClasses, parameters, distributionProvider);
        } catch (IOException | ReflectiveOperationException e) {
            throw new MojoExecutionException("Failed to split test classes", e);
        } finally {
            Thread.currentThread().setContextClassLoader(originalClassLoader);
        }
    }

    private static List<List<String>> splitAndVerify(
        List<String> testClasses,
        TestDistributionParameters parameters,
        DistributionProvider distributionProvider
    ) {
        List<List<String>> groups = distributionProvider.split(testClasses, parameters);
        if (groups.size() != parameters.getNumGroups()) {
            throw new IllegalArgumentException("Distribution provider returned " + groups.size() + " groups, " +
                    "but expected " + parameters.getNumGroups());
        }
        Set<String> testClassesSet = new LinkedHashSet<>(testClasses);
        for (int i = 0; i < groups.size(); i++) {
            List<String> group = groups.get(i);
            for (String testClassName : group) {
                if (!testClassesSet.remove(testClassName)) {
                    throw new IllegalArgumentException("Test class " + testClassName
                        + " from group " + (i + 1)
                        + " is not present in the discovered test classes list"
                        + " or duplicated");
                }
            }
        }
        if (!testClassesSet.isEmpty()) {
            throw new IllegalArgumentException("Discovered Test classes " + testClassesSet
                + " are not present in the distribution");
        }
        return groups;
    }

    private String getModuleName() {
        return project.getGroupId() + ":" + project.getArtifactId();
    }

    private List<URL> getClasspathUrls() {
        Collection<File> classpath = new TreeSet<>();
        for (Artifact artifact : project.getArtifacts()) {
            // include artifacts in all scopes (provided, compile, runtime, test)
            classpath.add(artifact.getFile());
        }
        classpath.add(classesDirectory);
        classpath.add(testClassesDirectory);
        return classpath.stream().map(SplitMojo::url).collect(Collectors.toList());
    }

    private List<String> scanTestClassesDirectory() {
        DirectoryScanner scanner = new DirectoryScanner(testClassesDirectory, new TestListResolver(includes, excludes));
        List<String> testClassNames = scanner.scan().getClasses();
        if (!excludeAbstractClasses) {
            return testClassNames;
        }

        List<String> result = new ArrayList<>();
        List<String> excluded = new ArrayList<>();
        for (String testClassName : testClassNames) {
            if (isAbstractOrInterface(testClassName)) {
                excluded.add(testClassName);
            } else {
                result.add(testClassName);
            }
        }
        if (!excluded.isEmpty()) {
            getLog().info("Excluded abstract test classes: " + Utils.getSimpleClassNames(excluded));
        }
        return result;
    }

    /**
     * Checks the class access flags via static analysis of the class file, without class loading.
     */
    private boolean isAbstractOrInterface(String className) {
        File classFile = new File(testClassesDirectory, className.replace('.', '/') + ".class");
        try (InputStream in = Files.newInputStream(classFile.toPath())) {
            int access = new ClassReader(in).getAccess();
            return (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE)) != 0;
        } catch (IOException | RuntimeException e) {
            // keep the class in the distribution, surefire/failsafe will report the problem if any
            getLog().warn("Failed to read class file " + classFile + " to check if it's abstract: " + e);
            return false;
        }
    }

    private static URL url(File file) {
        try {
            return file.toURI().toURL();
        } catch (MalformedURLException e) {
            throw new UncheckedIOException(e);
        }
    }
}
