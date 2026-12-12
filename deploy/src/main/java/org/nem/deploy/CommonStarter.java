package org.nem.deploy;

import java.io.*;
import java.net.*;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.logging.*;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.api.ContentResponse;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.MultiException;
import org.nem.core.metadata.*;
import org.nem.core.time.*;
import org.nem.core.utils.*;
import org.nem.deploy.server.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

/**
 * Simple jetty bootstrapper using the Servlet API 3.x with programmatic configuration.
 */
public class CommonStarter {
	private static final Logger LOGGER = Logger.getLogger(CommonStarter.class.getName());

	/**
	 * The publicly available system time provider.
	 */
	public static final TimeProvider TIME_PROVIDER;

	/**
	 * The meta data (name, version,...) for this application.
	 */
	public static final ApplicationMetaData META_DATA;

	/**
	 * The common starter.
	 */
	public static final CommonStarter INSTANCE = new CommonStarter();

	private static final long ASYNC_SHUTDOWN_DELAY = 200;

	private static final Closeable FILE_LOCK_HANDLE;

	private volatile AnnotationConfigApplicationContext appCtx;
	private NemConfigurationPolicy configurationPolicy;

	private final Collection<Server> servers = new CopyOnWriteArrayList<>();
	private final Object shutdownLock = new Object();
	private volatile boolean stopping;
	private volatile Runnable closeDatabase;
	private volatile ShutdownActions shutdownActions;

	static {
		// initialize logging before anything is logged; otherwise not all
		// settings will take effect
		final CommonConfiguration configuration = new CommonConfiguration();
		LoggingBootstrapper.bootstrap(configuration.getNemFolder());

		final File lockFile = Paths.get(configuration.getNemFolder(), configuration.getShortServerName().toLowerCase() + ".lock").toFile();
		FILE_LOCK_HANDLE = tryAcquireLock(lockFile);
		if (null == FILE_LOCK_HANDLE) {
			LOGGER.warning("Could not acquire exclusive lock to lock file");
		}

		// make sure to initialize these after bootstrapping logging as some of them write to the log
		TIME_PROVIDER = new SystemTimeProvider();
		META_DATA = MetaDataFactory.loadApplicationMetaData(CommonStarter.class, TIME_PROVIDER);
	}

	private static Closeable tryAcquireLock(final File lockFile) {
		LOGGER.info(String.format("Acquiring exclusive lock to lock file: %s", lockFile));
		return LockFile.tryAcquireLock(lockFile);
	}

	public static void main(final String[] args) {
		LOGGER.info("Starting embedded Jetty Server.");
		INSTANCE.bootAndWait(args);
		System.exit(1);
	}

	private void bootAndWait(final String[] args) {
		Runtime.getRuntime().addShutdownHook(new Thread(this::stopManagedServer, "nem-shutdown"));
		try {
			this.boot(args);
			for (final Server server : this.servers) {
				server.join();
			}
		} catch (final InterruptedException e) {
			LOGGER.log(Level.INFO, "Received signal to shutdown.");
		} catch (final Exception e) {
			LOGGER.log(Level.SEVERE, "Stopping Jetty Server.", e);
		} finally {
			this.stopManagedServer();
			// Last chance to save configuration
			LOGGER.info(String.format("%s %s shutdown...", META_DATA.getAppName(), META_DATA.getVersion()));
		}
	}

	private void initializeConfigurationPolicy() {
		this.appCtx = new AnnotationConfigApplicationContext();
		this.appCtx.scan("org.nem.specific.deploy.appconfig");
		this.appCtx.refresh();
		this.configurationPolicy = this.appCtx.getBean(NemConfigurationPolicy.class);
	}

	private void startServer(final Server server, final URL stopURL) throws Exception {
		try {
			server.start();
		} catch (final MultiException e) {
			final long bindExceptions = e.getThrowables().stream().filter(t -> t instanceof BindException).count();

			if (bindExceptions > 0) {
				LOGGER.log(Level.WARNING, "Port already used, trying to shutdown other instance");
				// We assume it is already running?
				// Kill the old one
				this.stopOtherInstance(stopURL);

				// One more try
				LOGGER.log(Level.WARNING, "Re-trying to start server.");
				server.start();
			} else {
				LOGGER.log(Level.SEVERE, "Could not start server.", e);
				return;
			}
		}
		LOGGER.info(String.format("%s is ready to serve. URL is \"%s\".", CommonStarter.META_DATA.getAppName(), server.getURI()));
	}

	/**
	 * Stops the server synchronously on the current thread.
	 */
	public void stopServer() {
		if (this.hasManagedShutdown()) {
			this.stopManagedServer();
			return;
		}
		this.stopJetty();
	}

	private void stopJetty() {
		for (final Server server : this.servers) {
			try {
				server.stop();
			} catch (final Exception e) {
				LOGGER.log(Level.SEVERE, "Can't stop server.", e);
			}
		}
	}

	/**
	 * Installs an ordered shutdown before opening an application-managed database.
	 *
	 * @param close The action that closes the database.
	 */
	public void manageDatabaseShutdown(final Runnable close) {
		this.closeDatabase = close;
	}

	/**
	 * Gets a value indicating whether or not the database is closed by the ordered shutdown.
	 *
	 * @return true if the database is closed by the ordered shutdown.
	 */
	public boolean hasManagedShutdown() {
		return null != this.closeDatabase;
	}

	/**
	 * Sets the actions that are run by the ordered shutdown.
	 *
	 * @param quiesce The action run before the servers are stopped.
	 * @param prepare The action run after the servers are stopped and before the application context is closed.
	 * @param finish The action run after the database is closed. It is passed true if the database closed cleanly.
	 */
	public void setShutdownActions(final Runnable quiesce, final Runnable prepare, final Consumer<Boolean> finish) {
		this.shutdownActions = new ShutdownActions(quiesce, prepare, finish);
	}

	private void stopManagedServer() {
		final Runnable close = this.closeDatabase;
		if (null == close) {
			return;
		}

		synchronized (this.shutdownLock) {
			if (this.stopping) {
				return;
			}
			this.stopping = true;
			final ShutdownActions actions = this.shutdownActions;
			if (null != actions) {
				this.invokeShutdownStep(actions.quiesce);
			}
			this.stopJetty();
			if (null != actions) {
				this.invokeShutdownStep(actions.prepare);
			}
			if (null != this.appCtx) {
				this.invokeShutdownStep(this.appCtx::close);
			}
			final boolean closed = this.invokeShutdownStep(close);
			if (null != actions) {
				this.invokeShutdownStep(() -> actions.finish.accept(closed));
			}
		}
	}

	private boolean invokeShutdownStep(final Runnable action) {
		try {
			action.run();
			return true;
		} catch (final RuntimeException e) {
			LOGGER.log(Level.SEVERE, "Managed shutdown step failed", e);
			return false;
		}
	}

	/**
	 * Stops the server asynchronously on a different thread.
	 *
	 * @return A future that will evaluate to true on success and false on failure.
	 */
	public CompletableFuture<Boolean> stopServerAsync() {
		LOGGER.info(String.format("Async shut-down initiated in %d msec.", ASYNC_SHUTDOWN_DELAY));

		final CompletableFuture<Boolean> future = new CompletableFuture<>();
		final Thread thread = new Thread(() -> {
			try {
				ExceptionUtils.propagateVoid(() -> Thread.sleep(ASYNC_SHUTDOWN_DELAY));
				this.stopServer();
				future.complete(true);
			} finally {
				future.complete(false);
			}
		});
		thread.start();
		return future;
	}

	private void stopOtherInstance(final URL stopURL) throws Exception {
		final HttpClient httpClient = new HttpClient();
		try {
			httpClient.start();
			LOGGER.info("Send shutdown to other instance...");
			final ContentResponse response = httpClient.GET(stopURL.toURI());
			if (response.getStatus() != HttpStatus.OK.value()) {
				LOGGER.info(String.format("Other instance returned %d: %s", response.getStatus(), response.getContentAsString()));
			} else {
				LOGGER.info("Pause 2 seconds");
				Thread.sleep(2000);
			}
		} finally {
			httpClient.stop();
		}
	}

	private void boot(final String[] args) throws Exception {
		this.initializeConfigurationPolicy();

		final CommonConfiguration configuration = this.configurationPolicy.loadConfig(args);

		if (null != this.configurationPolicy.getWebAppWebsockInitializerClass()) {
			LOGGER.info("Calling websocket start().");
			final Server server = new NemWebsockServerBootstrapper(this.appCtx, configuration, this.configurationPolicy).boot();
			this.start(server, configuration);
		}

		if (null != this.configurationPolicy.getWebAppInitializerClass()) {
			LOGGER.info("Calling start().");
			final Server server = new NemServerBootstrapper(this.appCtx, configuration, this.configurationPolicy).boot();
			this.start(server, configuration);
		}
	}

	private void start(final Server server, final CommonConfiguration configuration) throws Exception {
		if (this.stopping) {
			return;
		}
		if (this.hasManagedShutdown()) {
			this.servers.add(server);
			if (!this.stopping) {
				this.startServer(server, new URL(configuration.getShutdownUrl()));
			}
			if (this.stopping) {
				server.stop();
			}
			return;
		}
		this.startServer(server, new URL(configuration.getShutdownUrl()));
		this.servers.add(server);
	}

	private static final class ShutdownActions {
		private final Runnable quiesce;
		private final Runnable prepare;
		private final Consumer<Boolean> finish;

		private ShutdownActions(final Runnable quiesce, final Runnable prepare, final Consumer<Boolean> finish) {
			this.quiesce = quiesce;
			this.prepare = prepare;
			this.finish = finish;
		}
	}
}
