# Payment Settlement Engine
Takes payments, pays merchants once a day, and checks the bank's file. Java 21 and PostgreSQL.

```bash
export TEST_DATABASE_URL="jdbc:postgresql://localhost/payments_test?user=me&password=..."
mvn test
mvn compile exec:java -Dexec.mainClass=pay.LoadTest
BANK_SECRET=<at least 32 characters> mvn compile exec:java
```

## How it works
- **One order, one payment:** the merchant's order reference is unique, so a repeated request returns the first payment.
- **Bank notices** are signed, and arrive twice or out of order. A repeat changes nothing, and a failure never undoes a success.
- **Late money:** when a payment succeeds after it expired, the customer has already been charged. It is recorded and refunded in full.
- **Settlement:** payments minus fees, GST and refunds. Each worker takes one merchant with `SKIP LOCKED` and does everything in one transaction. If refunds are larger than sales, the debt is taken from the next payout.
- **Ledger:** every movement has sides that add up to zero, in whole paise.
- **Bank file:** streamed into PostgreSQL and compared in one query. It finds payments missing on either side, wrong amounts and double charges.

## Load test
| | |
|---|---|
| Live payments | 100,000 at 1,108 a second, with 110,120 repeated messages and 10,000 refunds |
| Settled | 1,100,000 payments for 2,000 merchants in 26.2 s by 8 workers |
| Workers that failed halfway | 47 |
| Bank file | 1,100,000 lines in 3.5 s, all 215 planted problems found |
| Money that does not add up | 0 |

1,000,000 of the settled payments were written directly to the database to make a large day. Everything ran on one 2-core machine.

## Limits
- No real bank or UPI network is connected.
