package info.openrocket.mcp;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import info.openrocket.core.document.OpenRocketDocument;

/**
 * In-memory session store of open {@link OpenRocketDocument} instances keyed by
 * short monotonic ids ({@code doc-1}, {@code doc-2}, ...), with per-document
 * locking and optimistic concurrency control via {@code revision}.
 */
public final class DocumentStore {

	private final AtomicLong idCounter = new AtomicLong(0);
	private final ConcurrentHashMap<String, ManagedDocument> documents = new ConcurrentHashMap<>();

	@FunctionalInterface
	public interface ReadAction<T> {
		T run(ManagedDocument doc);
	}

	@FunctionalInterface
	public interface MutateAction<T> {
		MutationOutcome<T> run(ManagedDocument doc);
	}

	/**
	 * Outcome of a mutating operation under a document lock.
	 *
	 * @param value   value to return to the caller
	 * @param changed {@code true} when document state changed (bumps revision and
	 *                marks dirty); {@code false} for idempotent no-ops
	 */
	public record MutationOutcome<T>(T value, boolean changed) {
		public static <T> MutationOutcome<T> changed(T value) {
			return new MutationOutcome<>(value, true);
		}

		public static <T> MutationOutcome<T> unchanged(T value) {
			return new MutationOutcome<>(value, false);
		}
	}

	public static final class ManagedDocument {
		private final String id;
		private final OpenRocketDocument document;
		private final ReentrantLock lock = new ReentrantLock();
		private long revision;
		private Path path;
		private boolean dirty;

		ManagedDocument(String id, OpenRocketDocument document, Path path, boolean dirty) {
			this.id = id;
			this.document = document;
			this.path = path;
			this.dirty = dirty;
			this.revision = 0L;
		}

		public String id() {
			return id;
		}

		public OpenRocketDocument document() {
			return document;
		}

		public long revision() {
			return revision;
		}

		public Path path() {
			return path;
		}

		public void setPath(Path path) {
			this.path = path;
		}

		public boolean dirty() {
			return dirty;
		}

		public void setDirty(boolean dirty) {
			this.dirty = dirty;
		}

		void bumpRevision() {
			this.revision++;
			this.dirty = true;
		}
	}

	public ManagedDocument register(OpenRocketDocument document, Path path) {
		String docId = "doc-" + idCounter.incrementAndGet();
		ManagedDocument entry = new ManagedDocument(docId, document, path, false);
		documents.put(docId, entry);
		return entry;
	}

	public <T> T read(String docId, ReadAction<T> action) {
		ManagedDocument entry = require(docId);
		entry.lock.lock();
		try {
			return action.run(entry);
		} finally {
			entry.lock.unlock();
		}
	}

	/**
	 * Runs a mutating action under the document lock after validating
	 * {@code expectedRevision}. When {@code addUndoPosition} is true, records an
	 * undo position on the {@link OpenRocketDocument} prior to executing the
	 * mutation (decision D2).
	 */
	public <T> T mutate(String docId, Long expectedRevision, String undoLabel,
			boolean addUndoPosition, MutateAction<T> action) {
		ManagedDocument entry = require(docId);
		entry.lock.lock();
		try {
			checkExpectedRevision(entry, expectedRevision);
			if (addUndoPosition && undoLabel != null) {
				entry.document().addUndoPosition(undoLabel);
			}
			MutationOutcome<T> outcome = action.run(entry);
			if (outcome.changed()) {
				entry.bumpRevision();
			}
			return outcome.value();
		} finally {
			entry.lock.unlock();
		}
	}

	public void close(String docId, boolean discard) {
		ManagedDocument entry = require(docId);
		entry.lock.lock();
		try {
			if (entry.dirty() && !discard) {
				throw new ToolException(
						ErrorCode.UNSAVED_CHANGES,
						"Document " + docId + " has unsaved changes (revision " + entry.revision() + ").",
						"Call save_document(doc_id=\"" + docId + "\") first, or call close_document(doc_id=\""
								+ docId + "\", discard=true) to discard changes.",
						Map.of("doc_id", docId, "revision", entry.revision()));
			}
			documents.remove(docId, entry);
		} finally {
			entry.lock.unlock();
		}
	}

	public List<String> openIds() {
		return List.copyOf(documents.keySet());
	}

	private ManagedDocument require(String docId) {
		ManagedDocument entry = docId == null ? null : documents.get(docId);
		if (entry == null) {
			Map<String, Object> details = new LinkedHashMap<>();
			details.put("open_documents", openIds());
			throw new ToolException(
					ErrorCode.UNKNOWN_DOC,
					"Unknown document id '" + docId + "'.",
					"Call new_document or open_document first, and pass the returned doc_id.",
					details);
		}
		return entry;
	}

	private static void checkExpectedRevision(ManagedDocument entry, Long expectedRevision) {
		if (expectedRevision != null && expectedRevision.longValue() != entry.revision()) {
			Map<String, Object> details = new LinkedHashMap<>();
			details.put("doc_id", entry.id());
			details.put("current_revision", entry.revision());
			details.put("expected_revision", expectedRevision);
			throw new ToolException(
					ErrorCode.REVISION_MISMATCH,
					"document " + entry.id() + " is at revision " + entry.revision()
							+ ", you passed " + expectedRevision + ".",
					"call get_design(doc_id=\"" + entry.id() + "\") and retry with expected_revision="
							+ entry.revision() + " (or omit expected_revision).",
					details);
		}
	}
}
