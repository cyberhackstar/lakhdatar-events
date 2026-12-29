# neelaEvents gate operations

## Before entry

1. Sign in online, open the assigned event and gate, and check that the correct event and gate appear. Use a trusted device in a normal browser window over HTTPS.
2. Once the event entry window opens, expand **Offline setup**. Agree on one lane count across all gates, from 1 to 16. Number the prepared devices from 1 to that count. Label each physical lane so staff can redirect guests.
3. Choose **Prepare offline** on each device. Each lane has a five-minute exclusive reservation, capped by event end, and supports up to 50,000 issued tickets. Choose enough lanes before starting. Changing the lane count requires waiting for all previous reservations to expire.
4. Keep the page open. Refresh lists online before the countdown expires. Closing or reloading loses the current list. A replacement device must wait for that lane to expire. The normal online scanner still works without preparation.

## During an outage

- Green **Entry accepted** means the server confirmed entry. Amber **Offline match** only means that this QR matched a recently downloaded list. Follow the venue's provisional admission policy. For strict single-entry enforcement, wait for server confirmation.
- A disconnected device cannot see a new refund, transfer, staff revocation, cancellation or check-in at an online gate. Route people to their assigned offline lanes and avoid mixing provisional and online entry for the same queue.
- Redirect wrong-lane results. Escalate missing, expired or duplicate tickets for online review. An interrupted online request may already have reached the server.
- The device stores pending scan proofs in IndexedDB, without raw QR credentials or attendee names. Keep the device and browser data until the queue clears. Never share the browser profile.

## Reconciliation

Reconnect before event close. Sync runs on reconnection and every 15 seconds with the scanner visible. If the page closed, reopen the same event and gate in the same browser with the same staff account. Use **Sync now** to retry. Authorization is rechecked and new entries must still be valid at sync time. The check-in timestamp reflects server acceptance. Offline scan time is recorded separately as a device estimate.

Review each conflict with the gate lead using the short scan reference. Acknowledgment clears the device warning and leaves the server record intact. Attendance reports only server-confirmed admissions. Check all devices for zero queued scans before releasing staff.

## Staging drill

Use test tickets on two physical scanners. Confirm exclusive lane setup, wrong-lane redirection, a duplicate on the same device, expiry, a lost connection during sync, browser reopening, a refund while disconnected and an online scan of the same ticket. Verify only one accepted check-in per ticket and compare gate counts with the attendance total.
