package org.vorpal.blade.framework.v3.configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

/// The order servers are filled in, and a cluster that cannot be read.
class ClusterOrderTest {

	@Test
	void serversSortWithTheirNumbersComparedAsNumbers() {
		List<String> names = new ArrayList<>(Arrays.asList("media10", "media2", "media0", "media1"));
		names.sort(Cluster.ORDER);
		assertEquals(Arrays.asList("media0", "media1", "media2", "media10"), names);
	}

	@Test
	void dynamicServerNamesSortTheSameWay() {
		List<String> names = new ArrayList<>(Arrays.asList("CLUST-2", "CLUST-10", "edge1", "CLUST-1"));
		names.sort(Cluster.ORDER);
		assertEquals(Arrays.asList("CLUST-1", "CLUST-2", "CLUST-10", "edge1"), names);
	}

	@Test
	void outsideWebLogicAClusterHasNoMembers() {
		assertTrue(Cluster.members("ANY_CLUSTER").isEmpty());
		assertNull(Cluster.url("ANY_CLUSTER"));
		assertTrue(Cluster.members("").isEmpty());
	}
}
