---
name: change-api
description: Rules for HTTP endpoints. Use before adding or changing an endpoint, request or response field, status code, authentication, idempotency or rate limiting.
---

# Change the API

1. Check the fixed contract in `CLAUDE.md`. Those paths, fields and status codes cannot change. Adding an optional response field is fine.
2. Change the OpenAPI file first, then the code, in the same commit.
3. Apply these rules:
   - User calls need a token. A user can see and check out only their own reservations and orders.
   - Return 409 only when stock is sold out or a state conflicts. Return 429 only when shedding load, always with `Retry-After`. Never use one for the other, because tests count them.
   - Limit by user, not by network address. All test traffic may come from one address.
   - The same `Idempotency-Key` with the same body returns the original order. The same key with a different body is an error.
   - Two checkouts for one reservation never create two orders, even with different keys.
   - Accept a correct webhook again without repeating its effect. Reject a wrong signature or an old timestamp.
   - Read or create a correlation ID, log it, return it and pass it on.
4. Add a test for the success case, each error status and a concurrent duplicate request.
