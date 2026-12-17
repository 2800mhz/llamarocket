package info.openrocket.core.ai.tools;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonObject;

import info.openrocket.core.document.OpenRocketDocument;
import info.openrocket.core.document.OpenRocketDocumentFactory;
import info.openrocket.core.document.StorageOptions;
import info.openrocket.core.file.GeneralRocketLoader;
import info.openrocket.core.file.GeneralRocketSaver;
import info.openrocket.core.file.RocketLoadException;
import info.openrocket.core.logging.ErrorSet;
import info.openrocket.core.logging.Warning;
import info.openrocket.core.logging.WarningSet;
import info.openrocket.core.rocketcomponent.RocketComponent;

/**
 * Document lifecycle service: create, load and save OpenRocket documents.
 *
 * <p>Path policy (allowed roots) is enforced by the caller; this service only
 * performs the local file operations it is handed.
 */
public final class DocumentService {

	private final DesignService designService = new DesignService();

	/**
	 * Creates a new document.
	 *
	 * @param template       {@code "basic"} for the conservative single-stage
	 *                       blueprint, {@code "empty"} for a bare rocket
	 * @param payloadMassKg  payload mass for the basic template (ignored for empty)
	 */
	public OpenRocketDocument create(String template, double payloadMassKg) {
		if (payloadMassKg < 0 || !Double.isFinite(payloadMassKg)) {
			throw new IllegalArgumentException("payload_mass_kg must be a finite number >= 0.");
		}
		if ("empty".equalsIgnoreCase(template)) {
			return OpenRocketDocumentFactory.createEmptyRocket();
		}
		if (template == null || "basic".equalsIgnoreCase(template)) {
			OpenRocketDocument document = OpenRocketDocumentFactory.createNewRocket();
			designService.createBasicRocket(document.getRocket(), payloadMassKg);
			return document;
		}
		throw new IllegalArgumentException("Unknown template '" + template + "'; valid values are: basic, empty.");
	}

	/** A loaded document together with any load warnings. */
	public record Loaded(OpenRocketDocument document, List<String> warnings) {}

	/** Loads an .ork / RockSim / RASAero file, auto-detecting the format. */
	public Loaded open(File file) throws RocketLoadException {
		GeneralRocketLoader loader = new GeneralRocketLoader(file);
		OpenRocketDocument document = loader.load();
		return new Loaded(document, toStringList(loader.getWarnings()));
	}

	/** A successful save together with byte count and save warnings/errors. */
	public record Saved(Path path, long bytes, List<String> warnings, List<String> errors) {}

	/** Saves the document as OpenRocket format and marks it saved at that path. */
	public Saved save(OpenRocketDocument document, File file) throws IOException {
		GeneralRocketSaver saver = new GeneralRocketSaver();
		try {
			saver.save(file, document, new StorageOptions());
		} catch (Exception e) {
			if (e instanceof IOException io) {
				throw io;
			}
			throw new IOException("Failed to save " + file + ": " + e.getMessage(), e);
		}
		document.setFile(file);
		document.setSaved(true);
		return new Saved(file.toPath(), file.length(),
				toStringList(saver.getWarnings()), toStringList(saver.getErrors()));
	}

	/** Number of components in the document's rocket tree. */
	public static int componentCount(OpenRocketDocument document) {
		int count = 0;
		for (RocketComponent ignored : document.getRocket()) {
			count++;
		}
		return count;
	}

	/** Compact design summary used by document-creation responses. */
	public JsonObject summarize(OpenRocketDocument document, int maxDepth) {
		return designService.designSummary(document, null, maxDepth);
	}

	private static List<String> toStringList(WarningSet warnings) {
		List<String> result = new ArrayList<>();
		if (warnings != null) {
			for (Warning warning : warnings) {
				result.add(warning.toString());
			}
		}
		return result;
	}

	private static List<String> toStringList(ErrorSet errors) {
		List<String> result = new ArrayList<>();
		if (errors != null) {
			for (Object error : errors) {
				result.add(String.valueOf(error));
			}
		}
		return result;
	}
}
