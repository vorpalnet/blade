package org.vorpal.blade.services.gateway;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.List;

import org.junit.Test;

/// [VirtualGateway#presentable]: an account may present only a number its trunk lists.
public class CallerIdTest {

	private static VirtualGateway trunk() {
		VirtualGateway vg = new VirtualGateway();
		vg.setCallerIds(List.of("13145550100", "+12095550101"));
		return vg;
	}

	@Test
	public void listedNumberIsPresentedAsConfigured() {
		assertEquals("13145550100", trunk().presentable("+13145550100"));
		assertEquals("+12095550101", trunk().presentable("12095550101"));
	}

	@Test
	public void unlistedOrNonNumericIsRefused() {
		assertNull(trunk().presentable("+13145550199"));
		assertNull(trunk().presentable("matellio"));
		assertNull(trunk().presentable(null));
		assertNull(new VirtualGateway().presentable("+13145550100"));
	}
}
