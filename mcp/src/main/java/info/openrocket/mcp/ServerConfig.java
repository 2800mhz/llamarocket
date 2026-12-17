package info.openrocket.mcp;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Runtime configuration for the LlamaRocket MCP server, primarily the
 * filesystem sandbox (allowed roots) for {@code open_document} and
 * {@code save_document}.
 */
public final class ServerConfig {

	public static final String ALLOWED_ROOTS_ENV = "LLAMAROCKET_MCP_ALLOWED_ROOTS";

	private final List<Path> allowedRoots;

	public ServerConfig(List<Path> allowedRoots) {
		if (allowedRoots == null || allowedRoots.isEmpty()) {
			throw new IllegalArgumentException("At least one allowed root is required.");
		}
		List<Path> normalized = new ArrayList<>(allowedRoots.size());
		for (Path root : allowedRoots) {
			normalized.add(normalizeRoot(root));
		}
		this.allowedRoots = Collections.unmodifiableList(normalized);
	}

	public static ServerConfig fromArgsAndEnv(String[] args, Map<String, String> env) {
		List<Path> roots = new ArrayList<>();
		if (args != null) {
			for (int i = 0; i < args.length; i++) {
				String arg = args[i];
				if ("--allowed-root".equals(arg)) {
					if (i + 1 >= args.length) {
						throw new IllegalArgumentException("--allowed-root requires a directory argument.");
					}
					roots.add(Path.of(args[++i]));
				} else if (arg != null && arg.startsWith("--allowed-root=")) {
					roots.add(Path.of(arg.substring("--allowed-root=".length())));
				}
			}
		}
		if (env != null) {
			String envRoots = env.get(ALLOWED_ROOTS_ENV);
			if (envRoots != null && !envRoots.isBlank()) {
				for (String part : envRoots.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
					if (!part.isBlank()) {
						roots.add(Path.of(part.trim()));
					}
				}
			}
		}
		if (roots.isEmpty()) {
			roots.add(Path.of("").toAbsolutePath());
		}
		return new ServerConfig(roots);
	}

	public List<Path> allowedRoots() {
		return allowedRoots;
	}

	/**
	 * Resolves and validates a path for reading an existing rocket file.
	 */
	public Path resolveOpenPath(String rawPath) {
		Path candidate = parseAgainstDefaultRoot(rawPath);
		Path resolved = resolveViaExistingAncestor(candidate);
		assertAllowed(resolved, rawPath);
		if (!Files.exists(candidate)) {
			throw new ToolException(
					ErrorCode.FILE_NOT_FOUND,
					"File does not exist: " + resolved,
					"Pass an existing .ork, .rkt, or .CDX1 file inside an allowed root, or call new_document.",
					Map.of("path", resolved.toString()));
		}
		if (!Files.isRegularFile(candidate)) {
			throw new ToolException(
					ErrorCode.BAD_ARGUMENT,
					"Path is not a regular file: " + resolved,
					"Pass a path to an .ork, .rkt, or .CDX1 rocket file.",
					Map.of("path", resolved.toString()));
		}
		try {
			Path real = candidate.toRealPath();
			assertAllowed(real, rawPath);
			return real;
		} catch (IOException e) {
			throw new ToolException(
					ErrorCode.FILE_NOT_FOUND,
					"Cannot access file '" + rawPath + "': " + e.getMessage(),
					"Check that the file exists and is readable within an allowed root.",
					Map.of());
		}
	}

	/**
	 * Resolves and validates a path for saving a rocket file, appending
	 * {@code .ork} when the filename has no extension.
	 */
	public Path resolveSavePath(String rawPath) {
		Path candidate = parseAgainstDefaultRoot(rawPath);
		Path fileNamePath = candidate.getFileName();
		if (fileNamePath == null) {
			throw new ToolException(
					ErrorCode.BAD_ARGUMENT,
					"Invalid file path: " + rawPath,
					"Pass a valid file path inside an allowed root (for example 'rocket.ork').");
		}
		String fileName = fileNamePath.toString();
		if (fileName.indexOf('.') < 0) {
			Path parent = candidate.getParent();
			candidate = parent == null ? Path.of(fileName + ".ork") : parent.resolve(fileName + ".ork");
			candidate = parseAgainstDefaultRoot(candidate.toString());
		}
		Path resolved = resolveViaExistingAncestor(candidate);
		assertAllowed(resolved, rawPath);
		if (Files.exists(resolved)) {
			try {
				Path real = resolved.toRealPath();
				assertAllowed(real, rawPath);
				return real;
			} catch (IOException e) {
				throw new ToolException(
						ErrorCode.PATH_NOT_ALLOWED,
						"Cannot resolve target file '" + rawPath + "': " + e.getMessage(),
						"Choose a writable file path inside an allowed root.");
			}
		}
		return resolved;
	}

	private Path parseAgainstDefaultRoot(String rawPath) {
		if (rawPath == null || rawPath.isBlank()) {
			throw new ToolException(
					ErrorCode.BAD_ARGUMENT,
					"Path must not be empty.",
					"Pass a file path inside one of the allowed roots: " + describeAllowedRoots());
		}
		try {
			Path parsed = Path.of(rawPath);
			if (!parsed.isAbsolute()) {
				parsed = allowedRoots.get(0).resolve(parsed);
			}
			return parsed.toAbsolutePath().normalize();
		} catch (InvalidPathException e) {
			throw new ToolException(
					ErrorCode.BAD_ARGUMENT,
					"Invalid path '" + rawPath + "': " + e.getMessage(),
					"Pass a valid local file path inside an allowed root.");
		}
	}

	private void assertAllowed(Path normalizedTarget, String rawPath) {
		for (Path root : allowedRoots) {
			if (normalizedTarget.startsWith(root)) {
				return;
			}
		}
		List<String> rootsText = allowedRoots.stream().map(Path::toString).collect(Collectors.toList());
		throw new ToolException(
				ErrorCode.PATH_NOT_ALLOWED,
				"Path '" + rawPath + "' resolves outside the allowed roots.",
				"Use a path inside one of the allowed roots: " + describeAllowedRoots(),
				Map.of("allowed_roots", rootsText));
	}

	private String describeAllowedRoots() {
		return allowedRoots.stream().map(Path::toString).collect(Collectors.joining(", "));
	}

	private static Path normalizeRoot(Path root) {
		Path abs = root.toAbsolutePath().normalize();
		if (Files.exists(abs)) {
			try {
				return abs.toRealPath();
			} catch (IOException ignored) {
				return abs;
			}
		}
		return abs;
	}

	private static Path resolveViaExistingAncestor(Path normalizedAbsolute) {
		List<Path> tail = new ArrayList<>();
		Path current = normalizedAbsolute;
		while (current != null && !Files.exists(current)) {
			Path name = current.getFileName();
			if (name != null) {
				tail.add(name);
			}
			current = current.getParent();
		}
		Path base = current != null ? normalizeRoot(current) : normalizedAbsolute.getRoot();
		if (base == null) {
			return normalizedAbsolute;
		}
		for (int i = tail.size() - 1; i >= 0; i--) {
			base = base.resolve(tail.get(i));
		}
		return base.normalize();
	}
}
