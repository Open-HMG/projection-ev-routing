# Live vehicle data

While subscribed, read SOC/range from HSCAN and auxiliary power from the HEV service every ten seconds. Auxiliary watts = 20 × climate + 10 × electronics + 20 × battery compressor + 100 × battery heater. Reject invalid/sentinel readings instead of treating them as zero; that costs only the auxiliary sample, not the BMS energy read with it. Source CAN-cache freshness is not independently established.

Nominal capacity comes from the HEV service's `BMS_EVENERGYCAPA` value (transaction 3, flag `0x35`, raw value × 2 Wh). Runtime selects the nearest pre-generated capacity profile within ±1,000 Wh: Ioniq 5 offers 58,000, 72,600, 77,400 or 84,000 Wh; EV6 offers 58,000, 77,400 or 84,000 Wh. A tied or more distant value between 30,000 and 120,000 Wh, read three polls running, gets an estimate: the nearest profile's charging powers over the reported capacity's energies, with the reported capacity as the maximum energy. It is logged as an estimate, and it hasn't been checked against such a pack. Anything else is rejected. Until a profile resolves, no EV status is sent and the worker retries every ten seconds. When a profile is selected, one log event records the reported Wh, selected profile Wh and their difference; the recurring status message does not repeat them.

HSCAN failures omit live battery/range fields; auxiliary reads remain independent. A successful SOC/range sample expires after 15 seconds within a polling operation. Current Wh and full-charge range are estimates from SOC and the BMS-reported nominal capacity.

Every status includes both JSON contracts. Valid auxiliary samples are averaged in one-minute windows and the result is rounded to the nearest 25 W. When the iPhone asks for the status and the last valid sample is over ten minutes old (a new drive, usually), the windows start afresh, without the old samples or average; if it asks again sooner, mid-drive say, the average stays. The unit's sleep counts as time. The sent consumption contract holds the profile default through the first window, then changes auxiliary power only at minute boundaries, only when the new average is 400 W or more from the one sent (Maps re-plans on a changed contract; the Android Auto half's climate power uses the same step), and retains the previous average if a window has no valid samples. The installed profile is not rewritten. The ten-second status interval, one-minute auxiliary policy and repeated-contract policy are implementation choices, not established Apple requirements.

The learned values (capacity, DC curve, consumption: [Contracts](CONTRACTS.md)) are read from the relay service when the iPhone asks for the status, and then stay for the session. If the relay doesn't answer yet (the unit may still be booting), they are asked for again before every status until it does; until then the profile's are sent. An answer that nothing is learned counts as an answer for the capacity and the curve.

The cold's share of the consumption may change during a session:

- once, by any amount, in the first two minutes: the relay may still hold the last drive's temperature when the session starts;
- after that only by 14.7 Wh/km or more (50 N of road load, from where Google Maps re-plans), and at most once in 15 minutes;
- never for want of a temperature: the one in use stays. The first temperature of a session is always taken, however late. If the Android Auto half says it has read none since it started, a cold in use since the session began may be the last drive's, so the next temperature counts as the first (once per session).

It is asked for with every status in the first two minutes, then once a minute.

After each status the CarPlay half tells the relay what was sent, for the [EV log](../../docs/LOGGING.md)'s `cp_*` columns. This happens after the unit's own lock is released, and nothing depends on it.
