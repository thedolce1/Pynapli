package com.pynapli.server.testsupport

import com.pynapli.server.account.IncomingActivityExport
import com.pynapli.server.account.IncomingActivityRows
import kotlinx.serialization.json.JsonArray

/** Export tests that aren't about incoming activity (SEC-7 #15): no rows. Production wires ActivityFeedExport. */
val NoIncomingActivity = IncomingActivityExport { IncomingActivityRows(JsonArray(emptyList()), moreLockedOnPlan = false) }
