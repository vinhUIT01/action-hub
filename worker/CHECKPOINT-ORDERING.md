# WebSocket replay ordering

Before the fix, two IDs arriving in one millisecond shared a cursor. Reconnecting
after the first returned zero alerts. The Node regression test reproduced this.

Hub now serializes queue changes, sends and replay reads. New IDs advance the
largest retained timestamp. Retries keep their timestamp and position. Existing
clients use the same numeric `since`. Previously stored ties keep their original
values, so a past partial delivery of a tied group cannot be inferred from
`since` alone.

`node worker/test.mjs` passed with fake sockets and storage, including clock
rollback, concurrent broadcasts, alarm cleanup, retry, legacy records and
recreating Hub over persisted state. No deployment or live hibernation test.
For a live check, disconnect after one alert in a burst and reconnect with its
`ts`. Verify that the remaining IDs arrive in order.
