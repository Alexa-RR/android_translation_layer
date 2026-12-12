package android.atl.carhost;

import java.util.Objects;

/**
 * One reading of the app's speedometer: the speed the app shows, the unit it shows it in, the
 * speed limit of the road it knows the car is on (in the same unit), and the speed in km/h. A car
 * head unit that draws a speedometer itself (the car page, over the app's map) shows these, the
 * way the app would have drawn them into its map.
 *
 * <p>There is no Android API through which an app tells its host its speedometer: an app draws
 * its own into the map surface. ATL takes the readings the app makes for itself instead: an app's
 * value class for a reading extends this class (teslalinux's launcher has a verified app version's
 * own reading class loaded as a subclass of this one, tools/apps/waze-speedometer.py), so every
 * reading the app makes is constructed here, and constructing one reports it to the car-app host
 * ({@link ATLCarHost#onSpeedometer}), which sends it to the renderers when it changed. The class
 * keeps the value semantics of such a reading: final fields, equals and hashCode over all of them
 * (a speed of -0.0 km/h and 0.0 km/h differ, as Double.compare has it), a toString naming them.
 *
 * <p>Two shapes of reading exist, one constructor each. The first has the four values above. The
 * second (Waze 5.28 on) also says whether the app shows metric units, and carries the app's own
 * average speed zone object (a section of road where the average speed is enforced; null outside
 * one). The zone is the app's class, so this one keeps it as an object: the app gets back exactly
 * what it passed in, and it counts for equals and hashCode as the app's own class counts it.
 *
 * <p>A speed below 0 means the app has no speed (no position), a speed limit of 0 or below that it
 * knows none for the road, a speed in km/h below 0 that it has none.
 */
public class ATLCarSpeedometer {
	/* metric: what the app said (the second shape), or not said (the first) */
	private static final int UNITS_UNSAID = 0;
	private static final int UNITS_METRIC = 1;
	private static final int UNITS_IMPERIAL = 2;

	private final int speed;
	private final String units;
	private final int unitSystem;
	private final int speedLimit;
	private final double speedKph;
	private final Object averageSpeedZone;

	public ATLCarSpeedometer(int speed, String units, int speedLimit, double speedKph) {
		this(speed, units, UNITS_UNSAID, speedLimit, speedKph, null);
	}

	/**
	 * A reading that also says whether the app shows metric units, and the app's average speed zone
	 * (null: none).
	 */
	public ATLCarSpeedometer(int speed, String units, boolean metric, int speedLimit, double speedKph,
	                         Object averageSpeedZone) {
		this(speed, units, metric ? UNITS_METRIC : UNITS_IMPERIAL, speedLimit, speedKph, averageSpeedZone);
	}

	private ATLCarSpeedometer(int speed, String units, int unitSystem, int speedLimit, double speedKph,
	                          Object averageSpeedZone) {
		this.speed = speed;
		this.units = Objects.requireNonNull(units, "units");
		this.unitSystem = unitSystem;
		this.speedLimit = speedLimit;
		this.speedKph = speedKph;
		this.averageSpeedZone = averageSpeedZone;
		ATLCarHost.onSpeedometer(this);
	}

	/** the speed the app shows, in {@link #getUnits}; below 0: none */
	public final int getSpeed() {
		return speed;
	}

	/** the unit the app shows speeds in, as the app names it (for example "km/h", "mph") */
	public final String getUnits() {
		return units;
	}

	/** the road's speed limit in {@link #getUnits}; 0 or below: none known */
	public final int getSpeedLimit() {
		return speedLimit;
	}

	/** the speed in km/h; below 0: none */
	public final double getSpeedKph() {
		return speedKph;
	}

	/**
	 * whether the app shows metric units: what the app said in a reading of the second shape, else
	 * the opposite of {@link #isMiles}
	 */
	public final boolean isMetric() {
		return unitSystem == UNITS_UNSAID ? !isMiles() : unitSystem == UNITS_METRIC;
	}

	/** the app's average speed zone, as the app passed it; null outside one or in the first shape */
	public final Object getAverageSpeedZone() {
		return averageSpeedZone;
	}

	/**
	 * whether the app's unit is miles per hour: what the app said, if it said; otherwise from 10 on,
	 * the shown (whole) speed is the km/h one in miles (whatever language the unit is named in);
	 * slower, the unit's English name
	 */
	public final boolean isMiles() {
		if (unitSystem != UNITS_UNSAID)
			return unitSystem == UNITS_IMPERIAL;
		if (speed >= 10 && speedKph > 0) {
			double ratio = speed / speedKph;
			return Math.abs(ratio - 0.621371) < Math.abs(ratio - 1.0);
		}
		return units.toLowerCase(java.util.Locale.ROOT).contains("mph");
	}

	/** the reading as the car-app channel's "speedometer" message (docs/UPSTREAM-NOTES.md) */
	final String toJson() {
		StringBuilder sb = new StringBuilder("{\"type\":\"speedometer\",\"speed\":").append(speed);
		sb.append(",\"units\":").append(org.json.JSONObject.quote(units));
		sb.append(",\"speedLimit\":").append(speedLimit);
		sb.append(",\"speedKph\":");
		if (Double.isNaN(speedKph) || Double.isInfinite(speedKph))
			sb.append(-1);
		else
			sb.append(Math.round(speedKph * 10) / 10.0);
		sb.append(",\"miles\":").append(isMiles());
		return sb.append('}').toString();
	}

	@Override
	public boolean equals(Object o) {
		if (this == o)
			return true;
		if (o == null || o.getClass() != getClass())
			return false;
		ATLCarSpeedometer r = (ATLCarSpeedometer)o;
		return speed == r.speed && units.equals(r.units) && unitSystem == r.unitSystem
		    && speedLimit == r.speedLimit && Double.compare(speedKph, r.speedKph) == 0
		    && Objects.equals(averageSpeedZone, r.averageSpeedZone);
	}

	@Override
	public int hashCode() {
		int h = (((speed * 31 + units.hashCode()) * 31 + speedLimit) * 31) + Double.hashCode(speedKph);
		if (unitSystem == UNITS_UNSAID)
			return h; /* the first shape: as before */
		return (h * 31 + (unitSystem == UNITS_METRIC ? 1231 : 1237)) * 31 + Objects.hashCode(averageSpeedZone);
	}

	@Override
	public String toString() {
		StringBuilder sb = new StringBuilder("Speedometer(speed=").append(speed).append(", units=").append(units);
		if (unitSystem != UNITS_UNSAID)
			sb.append(", metric=").append(unitSystem == UNITS_METRIC);
		sb.append(", speedLimit=").append(speedLimit).append(", speedKph=").append(speedKph);
		if (unitSystem != UNITS_UNSAID)
			sb.append(", averageSpeedZone=").append(averageSpeedZone);
		return sb.append(')').toString();
	}
}
