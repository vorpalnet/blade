package org.vorpal.blade.applications.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;

import javax.management.MBeanServer;
import javax.management.MBeanServerFactory;
import javax.management.ObjectName;
import javax.management.StandardMBean;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

class CrashRestartsTest {

	private static int crashes(ObjectNode s, String server) {
		return s.path("servers").path(server).path("crashes").size();
	}

	@Test
	void aNewActivationNoAdminStartedIsACrash() {
		ObjectNode s = new ObjectMapper().createObjectNode();
		CrashRestarts.observe(s, "engine1", 1000, 1500, false);
		assertEquals(0, crashes(s, "engine1"), "the first reading only sets where it starts");
		CrashRestarts.observe(s, "engine1", 1000, 2500, false);
		assertEquals(0, crashes(s, "engine1"), "the same run is no restart");
		CrashRestarts.observe(s, "engine1", 9000, 9500, false);
		assertEquals(1, crashes(s, "engine1"), "rig 2026-11-25: a killed engine1 that Node Manager restarted");
		assertEquals(9000, s.path("servers").path("engine1").path("crashes").get(0).asLong());
	}

	@Test
	void aNewActivationAnAdminStartedIsAChoice() {
		ObjectNode s = new ObjectMapper().createObjectNode();
		CrashRestarts.observe(s, "engine1", 1000, 1500, false);
		CrashRestarts.observe(s, "engine1", 9000, 9500, true);
		assertEquals(0, crashes(s, "engine1"));
	}

	@Test
	void anOldRecordByCountStartsOverByActivation() {
		ObjectNode s = new ObjectMapper().createObjectNode();
		s.with("servers").putObject("engine2").put("count", 10).putArray("crashes");
		CrashRestarts.observe(s, "engine2", 5000, 5500, false);
		assertEquals(0, crashes(s, "engine2"));
		assertEquals(5000, s.path("servers").path("engine2").path("activated").asLong());
	}

	@Test
	void anAdminsShutdownIsOnPurposeUntilTheServerStartsAgain() {
		ObjectNode s = new ObjectMapper().createObjectNode();
		CrashRestarts.observe(s, "engine0", 1_000, 1_000, false);
		CrashRestarts.stoppedByAdmin(s, "engine0", 5_000);
		assertEquals(5_000, s.path("servers").path("engine0").path("stopped").asLong(), "shut down by an admin");
		CrashRestarts.stoppedByAdmin(s, "engine0", 500);
		assertEquals(5_000, s.path("servers").path("engine0").path("stopped").asLong(), "an older task changes nothing");
		CrashRestarts.observe(s, "engine0", 9_000, 9_000, true);
		assertTrue(s.path("servers").path("engine0").path("stopped").isMissingNode(), "it runs again");
		CrashRestarts.stoppedByAdmin(s, "engine0", 5_000);
		assertTrue(s.path("servers").path("engine0").path("stopped").isMissingNode(), "a shutdown before its start is over");
	}

	/// The rig, 2026-11-27: an admin's WLST restart of engine2 at 17:19, then
	/// `systemctl restart weblogic` at 17:20. Neither failed.
	@Test
	void restartsAroundTheAdminServersOwnRestartAreChoices() {
		ObjectNode s = new ObjectMapper().createObjectNode();
		CrashRestarts.observe(s, "AdminServer", 1_000, 1_000, false);
		CrashRestarts.observe(s, "engine2", 1_000, 1_000, false);
		CrashRestarts.stoppedByAdmin(s, "engine2", 5_000); // the minute's reading saw engine2's shutdown task
		s.with("servers").with("AdminServer").put("leftInOrder", 8_000); // the dashboard's undeploy hook

		// the new AdminServer has lost every task: engine2's start, and its own restart never had one
		CrashRestarts.observe(s, "engine2", 7_000, 70_000, false);
		CrashRestarts.observe(s, "AdminServer", 60_000, 70_000, false);
		assertEquals(0, crashes(s, "engine2"), "an admin shut it down before it came back");
		assertEquals(0, crashes(s, "AdminServer"), "it left in order: a crash never runs the undeploy hook");
		assertTrue(s.path("servers").path("AdminServer").path("leftInOrder").isMissingNode());
	}

	@Test
	void aRedeployOfTheDashboardExcusesNoLaterCrash() {
		ObjectNode s = new ObjectMapper().createObjectNode();
		CrashRestarts.observe(s, "AdminServer", 1_000, 1_000, false);
		s.with("servers").with("AdminServer").put("leftInOrder", 5_000); // undeployed, server ran on
		CrashRestarts.observe(s, "AdminServer", 1_000, 6_000, false);
		CrashRestarts.observe(s, "AdminServer", 50_000, 60_000, false); // later killed, Node Manager restarts it
		assertEquals(1, crashes(s, "AdminServer"));
	}

	/// WLDF's accessor as the dashboard calls it: an AccessRuntime that looks
	/// up the ServerLog DataAccessRuntime, which counts matching records.
	public interface Access {
		ObjectName lookupWLDFDataAccessRuntime(String name) throws Exception;
	}

	public interface Data {
		int getDataRecordCount(long from, long until, String query);
	}

	private static MBeanServer serverWithLog(String server, int orderlyLines) throws Exception {
		MBeanServer dr = MBeanServerFactory.newMBeanServer();
		ObjectName data = new ObjectName("com.bea:ServerRuntime=" + server + ",Name=ServerLog,Type=WLDFDataAccessRuntime");
		dr.registerMBean(new StandardMBean((Data) (from, until, query) -> {
			assertTrue(query.contains("SHUTTING_DOWN") && query.contains("BEA-000388"), query);
			return orderlyLines;
		}, Data.class), data);
		dr.registerMBean(new StandardMBean((Access) name -> data, Access.class),
				new ObjectName("com.bea:ServerRuntime=" + server + ",Name=Accessor,Type=WLDFAccessRuntime,WLDFRuntime=WLDFRuntime"));
		return dr;
	}

	@Test
	void aRestartItsOwnLogShowsStoppingIsAChoice() throws Exception {
		// rig 2026-11-27: engine2 logged FORCE_SHUTTING_DOWN, then started again (no task explained it)
		assertTrue(CrashRestarts.stoppedInOrder(serverWithLog("engine2", 2), "engine2", 0, 1));
		// rig 2026-11-25: the killed engine1 wrote nothing on the way down
		assertFalse(CrashRestarts.stoppedInOrder(serverWithLog("engine1", 0), "engine1", 0, 1));
		// no accessor to ask: counted as before
		assertFalse(CrashRestarts.stoppedInOrder(MBeanServerFactory.newMBeanServer(), "engine1", 0, 1));
	}

	@Test
	void aRecordEditedByHandIsReadAgainNotOverwritten() throws Exception {
		// rig 2026-11-29: three false crashes removed from restarts.json came back a minute later
		Path saved = CrashRestarts.servers;
		CrashRestarts.servers = Paths.get("target", "crash-edit", "servers");
		try {
			Files.deleteIfExists(CrashRestarts.file());
			CrashRestarts.leaving(null, 1_000); // the dashboard writes its record
			ObjectMapper json = new ObjectMapper();
			ObjectNode edited = json.createObjectNode();
			edited.with("servers").with("engine1").putArray("crashes");
			Files.write(CrashRestarts.file(), json.writeValueAsBytes(edited));
			// the admin's edit, after the dashboard's last write
			Files.setLastModifiedTime(CrashRestarts.file(), FileTime.fromMillis(System.currentTimeMillis() + 60_000));
			CrashRestarts.leaving(null, 3_000);
			assertTrue(CrashRestarts.snapshot().path("servers").has("engine1"), "the edit was read");
			assertEquals(0, crashes((ObjectNode) CrashRestarts.snapshot(), "engine1"));
			assertTrue(new String(Files.readAllBytes(CrashRestarts.file())).contains("engine1"), "and kept on the next write");
		} finally {
			CrashRestarts.servers = saved;
		}
	}
}
