package org.vorpal.blade.services.fraud;

import java.io.Serializable;
import java.util.ArrayList;

import org.vorpal.blade.framework.v2.config.SessionParametersDefault;
import org.vorpal.blade.framework.v2.logging.LogParameters.LoggingLevel;
import org.vorpal.blade.framework.v2.logging.LogParametersDefault;

public class FraudSettingsSample extends FraudSettings implements Serializable {
	private static final long serialVersionUID = 1L;

	public FraudSettingsSample() {
		this.logging = new LogParametersDefault();
		this.logging.setLoggingLevel(LoggingLevel.INFO);
		this.session = new SessionParametersDefault();

		dataSource = "jdbc/BladeAnalytics";
		intervalSeconds = 300;
		windowMinutes = 180;
		applications = new ArrayList<>();
		exempt = new ArrayList<>();
		exempt.add("10.0.0.0/8");
		exempt.add("172.16.0.0/12");
		exempt.add("192.168.0.0/16");
		block = true;
		treatment = "decline";
		blockDays = 7;
		suffixDigits = 8;
		minPrefixes = 3;
		minCalls = 3;
	}
}
