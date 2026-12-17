/*******************************************************************************
 * Copyright (c) 2026 Contributors to the Eclipse Foundation
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0.
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *   initial API and implementation and/or initial documentation
 *******************************************************************************/
package org.eclipse.fordiac.ide.deployment.debug;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.debug.core.DebugException;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.ILaunchManager;
import org.eclipse.debug.core.Launch;
import org.eclipse.fordiac.ide.deployment.data.ConnectionDeploymentData;
import org.eclipse.fordiac.ide.deployment.data.FBDeploymentData;
import org.eclipse.fordiac.ide.deployment.debug.DeploymentLaunchConfigurationAttributes.DeploymentLaunchWatchpoint;
import org.eclipse.fordiac.ide.deployment.debug.snapshot.SnapshotTestModel;
import org.eclipse.fordiac.ide.deployment.debug.watch.IWatch;
import org.eclipse.fordiac.ide.deployment.devResponse.Data;
import org.eclipse.fordiac.ide.deployment.devResponse.DevResponseFactory;
import org.eclipse.fordiac.ide.deployment.devResponse.Port;
import org.eclipse.fordiac.ide.deployment.devResponse.Response;
import org.eclipse.fordiac.ide.deployment.devResponse.Watches;
import org.eclipse.fordiac.ide.deployment.exceptions.DeploymentException;
import org.eclipse.fordiac.ide.deployment.iec61499.executors.DeploymentExecutor;
import org.eclipse.fordiac.ide.deployment.iec61499.handlers.EthernetDeviceManagementCommunicationHandler;
import org.eclipse.fordiac.ide.deployment.interactors.AbstractDeviceManagementInteractor;
import org.eclipse.fordiac.ide.deployment.interactors.IDeviceManagementExecutorService;
import org.eclipse.fordiac.ide.model.libraryElement.AutomationSystem;
import org.eclipse.fordiac.ide.model.libraryElement.Device;
import org.eclipse.fordiac.ide.model.libraryElement.FB;
import org.eclipse.fordiac.ide.model.libraryElement.FBNetwork;
import org.eclipse.fordiac.ide.model.libraryElement.LibraryElementFactory;
import org.eclipse.fordiac.ide.model.libraryElement.Resource;
import org.eclipse.fordiac.ide.model.libraryElement.SimpleFBType;
import org.eclipse.fordiac.ide.model.libraryElement.SystemConfiguration;
import org.eclipse.fordiac.ide.model.libraryElement.VarDeclaration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DeploymentDebugDeviceReconnectTest {

	private static final Duration FAST_POLLING = Duration.ofMillis(30);
	private static final Duration TIMEOUT = Duration.ofSeconds(10);
	private static final String WATCH_PORT = "COUNT"; //$NON-NLS-1$

	private final List<DeploymentDebugDevice> devices = new CopyOnWriteArrayList<>();

	private AutomationSystem system;
	private Device device;
	private FB fb;
	private VarDeclaration countVar;
	private DeploymentDebugTarget target;

	@BeforeEach
	void setUp() throws DeploymentException {
		system = LibraryElementFactory.eINSTANCE.createAutomationSystem();
		system.setName("SYS"); //$NON-NLS-1$
		final SystemConfiguration sysConf = LibraryElementFactory.eINSTANCE.createSystemConfiguration();
		system.setSystemConfiguration(sysConf);

		device = LibraryElementFactory.eINSTANCE.createDevice();
		device.setName("DEV"); //$NON-NLS-1$
		sysConf.getDevices().add(device);

		final Resource resource = LibraryElementFactory.eINSTANCE.createResource();
		resource.setName("RES"); //$NON-NLS-1$
		device.getResource().add(resource);

		final FBNetwork network = LibraryElementFactory.eINSTANCE.createFBNetwork();
		resource.setFBNetwork(network);

		final SimpleFBType fbType = SnapshotTestModel.createSimpleFBType();
		fb = SnapshotTestModel.createFB(SnapshotTestModel.FB_NAME, fbType);
		fb.setInterface(fbType.getInterfaceList().instanceCopy());
		network.getNetworkElements().add(fb);

		countVar = fb.getInterface().getOutputVars().stream().filter(v -> WATCH_PORT.equals(v.getName())).findFirst()
				.orElseThrow();

		final ILaunch launch = new Launch(null, ILaunchManager.DEBUG_MODE, null);
		target = new DeploymentDebugTarget(system, Set.of(), launch, true, FAST_POLLING, List.of());
	}

	@AfterEach
	void tearDown() throws DebugException {
		for (final DeploymentDebugDevice debugDevice : devices) {
			if (debugDevice.canDisconnect()) {
				debugDevice.disconnect();
			}
		}
		if (target.canDisconnect()) {
			target.disconnect();
		}
	}

	@Test
	void reconnectsAfterTransientNetworkInterruptionAndClearsDisconnected() throws Exception {
		final FakeInteractor interactor = new FakeInteractor(device);
		interactor.watchValue.set("10"); //$NON-NLS-1$

		final DeploymentDebugDevice debugDevice = createDevice(interactor);
		debugDevice.connect();

		final IWatch watch = debugDevice.getWatches().get(countVar.getQualifiedName());
		assertNotNull(watch);
		await(() -> !watch.hasError() && "10".equals(watchValueString(watch)), //$NON-NLS-1$
				"Initial watch value should be 10"); //$NON-NLS-1$
		assertTrue(debugDevice.isAlive());
		assertFalse(debugDevice.isDisconnected());

		// Simulate network interruption: polling fails and two reconnect attempts fail
		interactor.failPolling.set(true);
		interactor.failedReconnectAttempts.set(2);

		await(() -> debugDevice.isDisconnected() && !debugDevice.isAlive() && watch.hasError()
				&& Messages.AbstractVariableWatch_Disconnected.equals(watchValueString(watch)),
				"Watch should show Disconnected on network error"); //$NON-NLS-1$
		assertFalse(debugDevice.isTerminated());
		assertTrue(debugDevice.canDisconnect());

		// FORTE becomes reachable again with watches intact
		interactor.watchValue.set("25"); //$NON-NLS-1$
		interactor.failPolling.set(false);

		await(() -> !debugDevice.isDisconnected() && debugDevice.isAlive() && !watch.hasError()
				&& "25".equals(watchValueString(watch)), //$NON-NLS-1$
				"Watch should clear Disconnected and show updated value after reconnect"); //$NON-NLS-1$
	}

	@Test
	void explicitDisconnectStopsReconnecting() throws Exception {
		final FakeInteractor interactor = new FakeInteractor(device);
		interactor.watchValue.set("1"); //$NON-NLS-1$

		final DeploymentDebugDevice debugDevice = createDevice(interactor);
		debugDevice.connect();

		final IWatch watch = debugDevice.getWatches().get(countVar.getQualifiedName());
		await(() -> !watch.hasError() && "1".equals(watchValueString(watch)), //$NON-NLS-1$
				"Initial watch value should be 1"); //$NON-NLS-1$

		// Keep FORTE unreachable
		interactor.failPolling.set(true);
		interactor.failedReconnectAttempts.set(Integer.MAX_VALUE);

		await(() -> debugDevice.isDisconnected()
				&& Messages.AbstractVariableWatch_Disconnected.equals(watchValueString(watch)),
				"Device should enter disconnected state"); //$NON-NLS-1$

		debugDevice.disconnect();
		final int attemptsAtDisconnect = interactor.connectCalls.get();

		assertFalse(debugDevice.canDisconnect());
		assertTrue(debugDevice.isDisconnected());
		assertFalse(debugDevice.isAlive());

		Thread.sleep(FAST_POLLING.toMillis() * 5);
		assertEquals(attemptsAtDisconnect, interactor.connectCalls.get());
	}

	@Test
	void terminateWhileDisconnectedMarksTerminatedAndStopsReconnecting() throws Exception {
		final FakeInteractor interactor = new FakeInteractor(device);
		final DeploymentDebugDevice debugDevice = createDevice(interactor);
		debugDevice.connect();

		interactor.failPolling.set(true);
		interactor.failedReconnectAttempts.set(Integer.MAX_VALUE);

		await(debugDevice::isDisconnected, "Device should enter disconnected state"); //$NON-NLS-1$
		assertTrue(debugDevice.canTerminate());

		debugDevice.terminate();
		assertTrue(debugDevice.isTerminated());
		assertFalse(debugDevice.isDisconnected());
		assertFalse(debugDevice.canDisconnect());
		assertFalse(debugDevice.canTerminate());
	}

	@Test
	void initialConnectFailureThrowsDebugExceptionWithoutReconnect() {
		final FakeInteractor interactor = new FakeInteractor(device);
		interactor.failInitialConnect.set(true);

		final DeploymentDebugDevice debugDevice = createDevice(interactor);
		assertThrows(DebugException.class, debugDevice::connect);
		assertFalse(debugDevice.isAlive());
	}

	@Test
	void endToEndTcpReconnectRestoresWatches() throws Exception {
		try (MockForteServer server = new MockForteServer()) {
			server.watchValue.set("42"); //$NON-NLS-1$

			final EthernetDeviceManagementCommunicationHandler commHandler = new EthernetDeviceManagementCommunicationHandler() {
				@Override
				public void connect(final String address) throws DeploymentException {
					super.connect("127.0.0.1:" + server.getPort()); //$NON-NLS-1$
				}
			};
			final DeploymentExecutor executor = new DeploymentExecutor(device, commHandler);
			final DeploymentDebugDevice debugDevice = new DeploymentDebugDevice(
					IDeviceManagementExecutorService.of(executor), device, target, true, FAST_POLLING,
					List.of(new DeploymentLaunchWatchpoint(countVar.getQualifiedName(), countVar.eClass(), "", false))); //$NON-NLS-1$
			devices.add(debugDevice);
			debugDevice.connect();

			final IWatch watch = debugDevice.getWatches().get(countVar.getQualifiedName());
			assertNotNull(watch);
			await(() -> !watch.hasError() && "42".equals(watchValueString(watch)), //$NON-NLS-1$
					"Initial TCP watch value should be 42"); //$NON-NLS-1$

			// Interrupt the TCP connection: drop client and refuse connections briefly while keeping FORTE watches
			server.simulateNetworkInterruption();
			await(() -> debugDevice.isDisconnected() && !debugDevice.isAlive() && watch.hasError()
					&& Messages.AbstractVariableWatch_Disconnected.equals(watchValueString(watch)),
					"Watch should show Disconnected on TCP interruption"); //$NON-NLS-1$

			// Make FORTE reachable again
			server.watchValue.set("99"); //$NON-NLS-1$
			server.resumeListening();

			await(() -> !debugDevice.isDisconnected() && debugDevice.isAlive() && !watch.hasError()
					&& "99".equals(watchValueString(watch)), //$NON-NLS-1$
					"Watch should recover and show 99 once FORTE is reachable again"); //$NON-NLS-1$
		}
	}

	@Test
	void ethernetHandlerDisconnectIsSafeAfterFailedConnect() throws Exception {
		final EthernetDeviceManagementCommunicationHandler handler = new EthernetDeviceManagementCommunicationHandler();
		handler.disconnect();
		try (ServerSocket closedSocket = new ServerSocket(0)) {
			final int unusedPort = closedSocket.getLocalPort();
			closedSocket.close();
			assertThrows(DeploymentException.class, () -> handler.connect("127.0.0.1:" + unusedPort)); //$NON-NLS-1$
			handler.disconnect();
			assertFalse(handler.isConnected());
		}
	}

	private DeploymentDebugDevice createDevice(final FakeInteractor interactor) {
		final DeploymentLaunchWatchpoint watchpoint = new DeploymentLaunchWatchpoint(countVar.getQualifiedName(),
				countVar.eClass(), "", false); //$NON-NLS-1$
		final DeploymentDebugDevice debugDevice = new DeploymentDebugDevice(
				IDeviceManagementExecutorService.of(interactor), device, target, true, FAST_POLLING,
				List.of(watchpoint));
		devices.add(debugDevice);
		return debugDevice;
	}

	private static String watchValueString(final IWatch watch) {
		try {
			return watch.getValue().getValueString();
		} catch (final DebugException e) {
			throw new AssertionError(e);
		}
	}

	private static void await(final BooleanSupplier condition, final String message) throws InterruptedException {
		final long deadline = System.nanoTime() + TIMEOUT.toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("Timed out waiting: " + message); //$NON-NLS-1$
			}
			Thread.sleep(20);
		}
	}

	private static final class FakeInteractor extends AbstractDeviceManagementInteractor {

		final AtomicBoolean connected = new AtomicBoolean();
		final AtomicBoolean failInitialConnect = new AtomicBoolean();
		final AtomicBoolean failPolling = new AtomicBoolean();
		final AtomicInteger failedReconnectAttempts = new AtomicInteger();
		final AtomicInteger connectCalls = new AtomicInteger();
		final AtomicReference<String> watchValue = new AtomicReference<>("0"); //$NON-NLS-1$

		FakeInteractor(final Device device) {
			super(device, null);
		}

		@Override
		public boolean isConnected() {
			return connected.get();
		}

		@Override
		public void connect() throws DeploymentException {
			connectCalls.incrementAndGet();
			if (failInitialConnect.get()) {
				throw new DeploymentException("Initial connect refused"); //$NON-NLS-1$
			}
			if (failedReconnectAttempts.get() > 0) {
				failedReconnectAttempts.decrementAndGet();
				throw new DeploymentException("Device unreachable"); //$NON-NLS-1$
			}
			connected.set(true);
		}

		@Override
		public void disconnect() throws DeploymentException {
			connected.set(false);
		}

		@Override
		public List<org.eclipse.fordiac.ide.deployment.devResponse.Resource> queryResources()
				throws DeploymentException {
			if (failPolling.get()) {
				throw new DeploymentException("Query timeout"); //$NON-NLS-1$
			}
			final org.eclipse.fordiac.ide.deployment.devResponse.Resource res = DevResponseFactory.eINSTANCE
					.createResource();
			res.setName("RES"); //$NON-NLS-1$
			return List.of(res);
		}

		@Override
		public Response readWatches() throws DeploymentException {
			if (failPolling.get()) {
				throw new DeploymentException("Read watches timeout"); //$NON-NLS-1$
			}
			final Response response = DevResponseFactory.eINSTANCE.createResponse();
			final Watches watches = DevResponseFactory.eINSTANCE.createWatches();
			final org.eclipse.fordiac.ide.deployment.devResponse.Resource res = DevResponseFactory.eINSTANCE
					.createResource();
			res.setName("RES"); //$NON-NLS-1$
			final org.eclipse.fordiac.ide.deployment.devResponse.FB fbResp = DevResponseFactory.eINSTANCE.createFB();
			fbResp.setName(SnapshotTestModel.FB_NAME);
			final Port port = DevResponseFactory.eINSTANCE.createPort();
			port.setName(WATCH_PORT);
			final Data data = DevResponseFactory.eINSTANCE.createData();
			data.setValue(watchValue.get());
			data.setForced("false"); //$NON-NLS-1$
			port.getDataValues().add(data);
			fbResp.getPorts().add(port);
			res.getFbs().add(fbResp);
			watches.getResources().add(res);
			response.setWatches(watches);
			return response;
		}

		@Override
		public boolean addWatch(final Resource resource, final String name) {
			return true;
		}

		@Override
		public boolean removeWatch(final Resource resource, final String name) {
			return true;
		}

		@Override
		public void triggerEvent(final Resource resource, final String name) {
			// not needed
		}

		@Override
		public void forceValue(final Resource resource, final String name, final String value) {
			// not needed
		}

		@Override
		public void clearForce(final Resource resource, final String name) {
			// not needed
		}

		@Override
		public void createResource(final Resource resource) {
			// not needed
		}

		@Override
		public void writeResourceParameter(final Resource resource, final String parameter, final String value) {
			// not needed
		}

		@Override
		public void writeDeviceParameter(final Device device, final String parameter, final String value) {
			// not needed
		}

		@Override
		public void createFBInstance(final FBDeploymentData fb, final Resource res) {
			// not needed
		}

		@Override
		public void writeFBParameter(final Resource resource, final String name, final String value) {
			// not needed
		}

		@Override
		public void writeFBParameter(final Resource resource, final String value, final FBDeploymentData fb,
				final VarDeclaration varDecl) {
			// not needed
		}

		@Override
		public void createConnection(final Resource res, final ConnectionDeploymentData connectionData) {
			// not needed
		}

		@Override
		public void startFB(final Resource res, final FBDeploymentData fb) {
			// not needed
		}

		@Override
		public void startResource(final Resource res) {
			// not needed
		}

		@Override
		public void resetResource(final String resName) {
			// not needed
		}

		@Override
		public void killResource(final String resName) {
			// not needed
		}

		@Override
		public void stopResource(final Resource res) {
			// not needed
		}

		@Override
		public void startDevice(final Device dev) {
			// not needed
		}

		@Override
		public void deleteResource(final String resName) {
			// not needed
		}

		@Override
		public void deleteFB(final Resource res, final FBDeploymentData fb) {
			// not needed
		}

		@Override
		public void deleteConnection(final Resource res, final ConnectionDeploymentData con) {
			// not needed
		}

		@Override
		public void killDevice(final Device dev) {
			// not needed
		}

		@Override
		public Response queryFBType(final org.eclipse.fordiac.ide.model.typelibrary.FBTypeEntry entry) {
			return DeploymentExecutor.EMPTY_RESPONSE;
		}

		@Override
		public Response queryDataType(final org.eclipse.fordiac.ide.model.typelibrary.DataTypeEntry entry) {
			return DeploymentExecutor.EMPTY_RESPONSE;
		}

		@Override
		public Response queryGlobalConstType(
				final org.eclipse.fordiac.ide.model.typelibrary.GlobalConstantsEntry entry) {
			return DeploymentExecutor.EMPTY_RESPONSE;
		}

		@Override
		public org.eclipse.fordiac.ide.deployment.IDeviceManagementCommunicationHandler createCommunicationHandler(
				final Device dev) {
			return null;
		}

		@Override
		public void readTraces(final Device dev, final String path) {
			// not needed
		}

		@Override
		public Optional<String> replayNextEvent(final Resource resource) {
			return Optional.empty();
		}
	}

	private static final class MockForteServer implements AutoCloseable {

		private static final Pattern ID_PATTERN = Pattern.compile("ID=\"([^\"]+)\""); //$NON-NLS-1$

		private final int port;
		final AtomicReference<String> watchValue = new AtomicReference<>("0"); //$NON-NLS-1$
		private final AtomicBoolean interrupted = new AtomicBoolean();
		private final AtomicBoolean closed = new AtomicBoolean();
		private final AtomicBoolean watchInstalled = new AtomicBoolean();
		private volatile ServerSocket serverSocket;
		private volatile Socket activeClient;
		private final Thread serverThread;

		MockForteServer() throws IOException {
			final ServerSocket ss = new ServerSocket();
			ss.setReuseAddress(true);
			ss.bind(new InetSocketAddress("127.0.0.1", 0)); //$NON-NLS-1$
			this.port = ss.getLocalPort();
			this.serverSocket = ss;
			this.serverThread = new Thread(this::serve, "mock-forte-server"); //$NON-NLS-1$
			this.serverThread.setDaemon(true);
			this.serverThread.start();
		}

		int getPort() {
			return port;
		}

		void simulateNetworkInterruption() throws IOException {
			interrupted.set(true);
			final ServerSocket ss = serverSocket;
			serverSocket = null;
			if (ss != null) {
				ss.close();
			}
			final Socket client = activeClient;
			activeClient = null;
			if (client != null) {
				client.close();
			}
		}

		synchronized void resumeListening() throws IOException {
			if (closed.get() || serverSocket != null) {
				return;
			}
			final ServerSocket ss = new ServerSocket();
			ss.setReuseAddress(true);
			ss.bind(new InetSocketAddress("127.0.0.1", port)); //$NON-NLS-1$
			serverSocket = ss;
			interrupted.set(false);
			notifyAll();
		}

		private void serve() {
			while (!closed.get()) {
				try {
					final ServerSocket ss;
					synchronized (this) {
						while (!closed.get() && (interrupted.get() || serverSocket == null)) {
							wait(20);
						}
						ss = serverSocket;
					}
					if (ss == null || closed.get()) {
						continue;
					}
					final Socket client = ss.accept();
					activeClient = client;
					handleClient(client);
				} catch (final InterruptedException e) {
					Thread.currentThread().interrupt();
					break;
				} catch (final IOException e) {
					// expected when simulateNetworkInterruption closes socket
				}
			}
		}

		private void handleClient(final Socket client) {
			try (client;
					DataInputStream in = new DataInputStream(client.getInputStream());
					DataOutputStream out = new DataOutputStream(client.getOutputStream())) {
				while (!closed.get() && !interrupted.get()) {
					in.readByte();
					final int destLen = in.readUnsignedShort();
					final byte[] destBytes = in.readNBytes(destLen);
					if (destBytes.length < destLen) {
						break;
					}
					in.readByte();
					final int reqLen = in.readUnsignedShort();
					final byte[] reqBytes = in.readNBytes(reqLen);
					if (reqBytes.length < reqLen) {
						break;
					}
					final String req = new String(reqBytes, StandardCharsets.US_ASCII);
					final String resp = buildResponse(req);
					final byte[] respBytes = resp.getBytes(StandardCharsets.US_ASCII);
					out.writeByte(80);
					out.writeShort(respBytes.length);
					out.write(respBytes);
					out.flush();
				}
			} catch (final EOFException e) {
				// client closed cleanly
			} catch (final IOException e) {
				// expected during simulated interruption
			}
		}

		private String buildResponse(final String req) {
			final Matcher matcher = ID_PATTERN.matcher(req);
			final String id = matcher.find() ? matcher.group(1) : "0"; //$NON-NLS-1$
			if (req.contains("Action=\"CREATE\"><Watch")) { //$NON-NLS-1$
				watchInstalled.set(true);
				return "<Response ID=\"" + id + "\" />"; //$NON-NLS-1$ //$NON-NLS-2$
			}
			if (req.contains("<Watches/>") && watchInstalled.get()) { //$NON-NLS-1$
				return "<Response ID=\"" + id + "\"><Watches><Resource name=\"RES\"><FB name=\"" //$NON-NLS-1$ //$NON-NLS-2$
						+ SnapshotTestModel.FB_NAME + "\"><Port name=\"" + WATCH_PORT + "\"><Data value=\"" //$NON-NLS-1$ //$NON-NLS-2$
						+ watchValue.get() + "\" forced=\"false\"/></Port></FB></Resource></Watches></Response>"; //$NON-NLS-1$
			}
			if (req.contains("FB Name=\"*\" Type=\"*\"")) { //$NON-NLS-1$
				return "<Response ID=\"" + id //$NON-NLS-1$
						+ "\"><FBList><FB name=\"RES\" type=\"EMB_RES\" status=\"RUNNING\"/></FBList></Response>"; //$NON-NLS-1$
			}
			return "<Response ID=\"" + id + "\" />"; //$NON-NLS-1$ //$NON-NLS-2$
		}

		@Override
		public void close() throws IOException {
			closed.set(true);
			simulateNetworkInterruption();
			synchronized (this) {
				notifyAll();
			}
		}
	}
}
