package info.openrocket.mcp;

import info.openrocket.core.ai.tools.DesignService;
import info.openrocket.core.ai.tools.DocumentService;
import info.openrocket.core.ai.tools.MotorService;
import info.openrocket.core.ai.tools.SimulationService;

/**
 * Shared services and state wired into MCP tool, resource, and prompt handlers.
 */
public final class ServerContext {

	private final ServerConfig config;
	private final DocumentStore documents;
	private final DocumentService documentService;
	private final DesignService designService;
	private final SimulationService simulationService;
	private final MotorService motorService;

	public ServerContext(ServerConfig config) {
		this(config, new DocumentStore(), new DocumentService(), new DesignService(),
				new SimulationService(), new MotorService());
	}

	public ServerContext(ServerConfig config, DocumentStore documents, DocumentService documentService,
			DesignService designService, SimulationService simulationService, MotorService motorService) {
		this.config = config;
		this.documents = documents;
		this.documentService = documentService;
		this.designService = designService;
		this.simulationService = simulationService;
		this.motorService = motorService;
	}

	public ServerConfig config() {
		return config;
	}

	public DocumentStore documents() {
		return documents;
	}

	public DocumentService documentService() {
		return documentService;
	}

	public DesignService designService() {
		return designService;
	}

	public SimulationService simulationService() {
		return simulationService;
	}

	public MotorService motorService() {
		return motorService;
	}
}
