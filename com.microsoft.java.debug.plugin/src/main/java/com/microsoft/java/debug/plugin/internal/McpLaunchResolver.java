/*******************************************************************************
* Copyright (c) 2026 Microsoft Corporation and others.
* All rights reserved. This program and the accompanying materials
* are made available under the terms of the Eclipse Public License v1.0
* which accompanies this distribution, and is available at
* http://www.eclipse.org/legal/epl-v10.html
*
* Contributors:
*     Microsoft Corporation - initial API and implementation
*******************************************************************************/

package com.microsoft.java.debug.plugin.internal;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.lang3.StringUtils;
import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.ls.core.internal.BuildWorkspaceStatus;
import org.eclipse.jdt.ls.core.internal.ProjectUtils;
import org.eclipse.jdt.ls.core.internal.ResourceUtils;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.microsoft.java.debug.core.adapter.sharing.GuestArguments;
import com.microsoft.java.debug.core.adapter.sharing.GuestException;
import com.microsoft.java.debug.core.protocol.JsonUtils;
import com.microsoft.java.debug.core.protocol.Requests.AttachArguments;
import com.microsoft.java.debug.core.protocol.Requests.CONSOLE;
import com.microsoft.java.debug.core.protocol.Requests.LaunchArguments;
import com.microsoft.java.debug.core.protocol.Requests.ShortenApproach;

/**
 * Turns the few arguments with which an MCP client launches or attaches to a program into the complete arguments of the DAP request. For a
 * launch it does what the VS Code extension does with an entry of launch.json: it finds the main class, builds, and gets the class path.
 */
final class McpLaunchResolver {
    /** Windows allows 32767 characters, other systems more. */
    private static final int MAX_COMMAND_LENGTH = 30_000;
    private static final int MAX_PROBLEMS = 50;

    private final IProgressMonitor monitor;

    McpLaunchResolver(IProgressMonitor monitor) {
        this.monitor = monitor;
    }

    /**
     * Gets the arguments for the debug adapter.
     *
     * @param command "launch" or "attach"
     */
    JsonObject resolve(String command, JsonObject json) throws GuestException {
        GuestArguments arguments = new GuestArguments(json);
        if ("attach".equals(command)) {
            return JsonUtils.toJsonTree(resolveAttach(arguments), AttachArguments.class).getAsJsonObject();
        }
        try {
            LaunchArguments launch = resolveLaunch(arguments, readEnvironment(json));
            return JsonUtils.toJsonTree(launch, LaunchArguments.class).getAsJsonObject();
        } catch (GuestException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new GuestException(GuestException.LAUNCH_FAILED, "Failed to prepare the launch: " + e.getMessage(), e);
        }
    }

    private static AttachArguments resolveAttach(GuestArguments arguments) throws GuestException {
        AttachArguments attach = new AttachArguments();
        attach.type = "java";
        attach.request = "attach";
        attach.hostName = StringUtils.defaultString(arguments.getString("hostName"), "localhost");
        arguments.requireLong("port");
        attach.port = arguments.getInt("port", 0, 1, 65_535);
        attach.timeout = arguments.getInt("timeoutMs", attach.timeout, 1_000, 600_000);
        attach.projectName = readProjectName(arguments);
        return attach;
    }

    private LaunchArguments resolveLaunch(GuestArguments arguments, Map<String, String> environment) throws Exception {
        LaunchArguments launch = new LaunchArguments();
        launch.type = "java";
        launch.request = "launch";
        launch.name = arguments.getString("name");
        launch.console = CONSOLE.internalConsole;
        launch.encoding = "UTF-8";
        launch.args = StringUtils.defaultString(arguments.getString("args"));
        // Without this, Java 19 and later print in the encoding of the operating system.
        launch.vmArgs = "-Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 " + StringUtils.defaultString(arguments.getString("vmArgs"));
        launch.env = environment;
        launch.stopOnEntry = arguments.getBoolean("stopOnEntry", false);
        launch.cwd = arguments.getString("cwd");
        if (launch.cwd != null && !(new File(launch.cwd).isAbsolute() && new File(launch.cwd).isDirectory())) {
            throw new GuestException(GuestException.INVALID_REQUEST, "'cwd' must be the absolute path of a directory, but it is '" + launch.cwd + "'.");
        }
        boolean isBuildWanted = arguments.getBoolean("build", true);
        launch.projectName = readProjectName(arguments);

        if (isBuildWanted) {
            // An agent edits files on disk, and may be faster than the editor in telling the workspace about it.
            for (IJavaProject project : ProjectUtils.getJavaProjects()) {
                project.getProject().refreshLocal(IResource.DEPTH_INFINITE, monitor);
            }
        }
        MainClass mainClass = findMainClass(arguments.getString("mainClass"), launch.projectName);
        launch.mainClass = mainClass.mainClass;
        launch.projectName = mainClass.projectName;
        IProject project = JdtUtils.getMainProject(launch.projectName, launch.mainClass);
        if (isBuildWanted) {
            build(launch, project);
        }

        List<Object> target = Arrays.asList(launch.mainClass, launch.projectName);
        String[][] paths = new ResolveClasspathsHandler().resolveClasspaths(target);
        launch.modulePaths = paths[0];
        launch.classPaths = paths[1];
        launch.javaExec = ResolveJavaExecutableHandler.resolveJavaExecutable(target);
        if (launch.cwd == null && project != null) {
            launch.cwd = getWorkingDirectory(project).toOSString();
        }
        if (usesPreviewFeatures(launch)) {
            launch.vmArgs += " --enable-preview";
        }
        // The method that computes the length changes the arguments.
        LaunchArguments copy = JsonUtils.fromJson(JsonUtils.toJson(launch), LaunchArguments.class);
        if (LaunchCommandHandler.getLaunchCommandLength(copy) > MAX_COMMAND_LENGTH) {
            launch.shortenCommandLine = supportsArgumentFiles(launch.javaExec) ? ShortenApproach.ARGFILE : ShortenApproach.JARMANIFEST;
        }
        return launch;
    }

    private static Map<String, String> readEnvironment(JsonObject json) throws GuestException {
        JsonElement environment = json == null ? null : json.get("env");
        if (environment == null || environment.isJsonNull()) {
            return null;
        }
        Map<String, String> variables = new LinkedHashMap<>();
        if (environment.isJsonObject()) {
            for (Map.Entry<String, JsonElement> variable : environment.getAsJsonObject().entrySet()) {
                if (variable.getValue().isJsonPrimitive()) {
                    variables.put(variable.getKey(), variable.getValue().getAsString());
                }
            }
        }
        if (!environment.isJsonObject() || variables.size() < environment.getAsJsonObject().size()) {
            throw new GuestException(GuestException.INVALID_REQUEST, "'env' must be an object whose values are strings.");
        }
        return variables;
    }

    private static String readProjectName(GuestArguments arguments) throws GuestException {
        String name = arguments.getString("projectName");
        List<String> names = Stream.of(ProjectUtils.getJavaProjects()).map(IJavaProject::getElementName).toList();
        if (name != null && !names.contains(name)) {
            throw new McpException(McpException.NO_SUCH_PROJECT, String.format("There is no Java project '%s'. %s", name,
                    names.isEmpty() ? "The workspace has none." : "The workspace has: " + String.join(", ", names) + "."));
        }
        return name;
    }

    /**
     * Finds the one main class that is meant.
     *
     * @param name the class with or without its package and module, or null if there should be only one
     */
    private static MainClass findMainClass(String name, String projectName) throws GuestException, CoreException {
        List<Object> scope = projectName == null ? Collections.emptyList() : Collections.singletonList(projectName);
        // The handler returns what VS Code gets as JSON.
        String json = JsonUtils.toJson(new ResolveMainClassHandler().resolveMainClass(scope));
        List<MainClass> all = Arrays.asList(JsonUtils.fromJson(json, MainClass[].class));
        String className = getClassName(name);
        List<MainClass> matches = all;
        if (name != null) {
            matches = filter(all, candidate -> candidate.equals(className));
            if (matches.isEmpty()) {
                matches = filter(all, candidate -> candidate.endsWith("." + className) || candidate.endsWith("$" + className));
            }
        }
        if (matches.size() == 1) {
            return matches.get(0);
        }
        if (matches.isEmpty() && name != null && projectName != null && JdtUtils.getJavaProject(projectName).findType(className) != null) {
            // It comes from a library, where the search does not look.
            return new MainClass(name, projectName);
        }

        String place = projectName == null ? "the workspace" : "the project '" + projectName + "'";
        String message;
        if (all.isEmpty()) {
            message = "There is no class with a main method in " + place + ".";
        } else if (matches.isEmpty()) {
            message = String.format("There is no class '%s' with a main method in %s. Choose one of the candidates, "
                    + "or name the project as well if the class comes from a library.", name, place);
        } else {
            message = String.format("There are %d classes with a main method in %s that could be meant. "
                    + "Choose one of the candidates with mainClass and projectName.", matches.size(), place);
        }
        throw new McpException(McpException.AMBIGUOUS, message, "candidates", matches.isEmpty() ? all : matches);
    }

    private static List<MainClass> filter(List<MainClass> mainClasses, Predicate<String> condition) {
        return mainClasses.stream().filter(candidate -> condition.test(getClassName(candidate.mainClass))).toList();
    }

    /**
     * Removes the module from the name of a main class.
     */
    private static String getClassName(String mainClass) {
        return mainClass == null ? null : mainClass.substring(mainClass.indexOf('/') + 1);
    }

    private void build(LaunchArguments launch, IProject project) throws GuestException, CoreException {
        Compile.CompileParams params = new Compile().new CompileParams();
        params.mainClass = launch.mainClass;
        params.projectName = launch.projectName;
        Object status = Compile.compile(params, monitor);
        if (status == BuildWorkspaceStatus.SUCCEED) {
            return;
        }
        List<Problem> problems = Compile.findErrors(project, launch.mainClass).stream().map(Problem::new).collect(Collectors.toList());
        String message = problems.isEmpty() ? "The build failed. The log of the Java language server says why."
                : String.format("The build found %d errors. Fix them, or launch with build:false to run what was compiled last.", problems.size());
        throw new McpException(McpException.BUILD_FAILED, message, "problems", problems.subList(0, Math.min(problems.size(), MAX_PROBLEMS)));
    }

    /**
     * Gets the open folder that contains the project, or the directory of the project itself.
     */
    private static IPath getWorkingDirectory(IProject project) {
        IPath location = ProjectUtils.getProjectRealFolder(project);
        return McpEndpoint.getWorkspaceFolders().stream()
                .filter(folder -> ResourceUtils.isContainedIn(location, List.of(folder)))
                .max(Comparator.comparingInt(IPath::segmentCount))
                .orElse(location);
    }

    private static boolean usesPreviewFeatures(LaunchArguments launch) {
        ProjectSettingsChecker.ProjectSettingsCheckerParams params = new ProjectSettingsChecker.ProjectSettingsCheckerParams();
        params.className = launch.mainClass;
        params.projectName = launch.projectName;
        params.inheritedOptions = true;
        params.expectedOptions = Collections.singletonMap(JavaCore.COMPILER_PB_ENABLE_PREVIEW_FEATURES, JavaCore.ENABLED);
        return ProjectSettingsChecker.check(params);
    }

    /**
     * Whether the Java runtime reads arguments from a file. That came with Java 9, and so did the file that is looked for here.
     */
    private static boolean supportsArgumentFiles(String javaExecutable) {
        return javaExecutable == null || Files.exists(Path.of(javaExecutable).resolveSibling("../lib/modules"));
    }

    private static final class MainClass {
        private final String mainClass;
        private final String projectName;
        /** It is missing for a class from a library. */
        private String filePath;

        private MainClass(String mainClass, String projectName) {
            this.mainClass = mainClass;
            this.projectName = projectName;
        }
    }

    private static final class Problem {
        private final String path;
        private final Integer line;
        private final String message;

        private Problem(IMarker marker) {
            IPath location = marker.getResource().getLocation();
            int lineNumber = marker.getAttribute(IMarker.LINE_NUMBER, 0);
            this.path = location == null ? null : location.toOSString();
            this.line = lineNumber > 0 ? (Integer) lineNumber : null;
            this.message = marker.getAttribute(IMarker.MESSAGE, "");
        }
    }
}
