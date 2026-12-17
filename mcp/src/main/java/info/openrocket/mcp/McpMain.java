package info.openrocket.mcp;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.util.concurrent.CountDownLatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import info.openrocket.core.startup.OpenRocketCore;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;

/**
 * Headless stdio entry point for the LlamaRocket MCP server.
 *
 * <p>Stdout hygiene: {@code System.out} is captured exclusively for the MCP
 * JSON-RPC transport at the very start of {@link #main}, and {@code System.out}
 * is immediately redirected to {@code System.err} before any logging, Guice, or
 * OpenRocket initialization occurs.
 */
public final class McpMain {

	private McpMain() {
	}

	public static void main(String[] args) {
		InputStream protocolIn = System.in;
		PrintStream protocolOut = System.out;
		System.setOut(System.err);
		System.setProperty("java.awt.headless", "true");

		Logger log = LoggerFactory.getLogger(McpMain.class);
		CountDownLatch eofLatch = new CountDownLatch(1);
		InputStream monitoredIn = new EofSignalingInputStream(protocolIn, eofLatch);

		try {
			ServerConfig config = ServerConfig.fromArgsAndEnv(args, System.getenv());
			StdioServerTransportProvider transport = new StdioServerTransportProvider(
					McpJsonDefaults.getMapper(), monitoredIn, protocolOut);

			OpenRocketCore.initialize();
			ServerContext context = new ServerContext(config);
			McpSyncServer server = McpServerFactory.build(transport, context);

			Runtime.getRuntime().addShutdownHook(new Thread(() -> {
				try {
					server.closeGracefully();
				} catch (Throwable ignored) {
					// Best-effort cleanup on JVM shutdown.
				}
			}, "llamarocket-mcp-shutdown"));

			log.info("LlamaRocket MCP server started over stdio (allowedRoots={})", config.allowedRoots());

			eofLatch.await();
			server.closeGracefully();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (Throwable t) {
			log.error("Fatal error starting LlamaRocket MCP server", t);
			System.exit(1);
		}
		System.exit(0);
	}

	private static final class EofSignalingInputStream extends FilterInputStream {
		private final CountDownLatch latch;

		EofSignalingInputStream(InputStream in, CountDownLatch latch) {
			super(in);
			this.latch = latch;
		}

		@Override
		public int read() throws IOException {
			int b = super.read();
			if (b == -1) {
				latch.countDown();
			}
			return b;
		}

		@Override
		public int read(byte[] b, int off, int len) throws IOException {
			int n = super.read(b, off, len);
			if (n == -1) {
				latch.countDown();
			}
			return n;
		}

		@Override
		public void close() throws IOException {
			try {
				super.close();
			} finally {
				latch.countDown();
			}
		}
	}
}
