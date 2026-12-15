# PredictFun MM (Android)

Android client for Predict.fun market data and a conservative PAPER market-making simulator.

## Current scope

- Lists up to 100 open markets.
- Loads REST order books and subscribes to live order-book updates over WebSocket.
- Displays public match events separately from hypothetical PAPER fills.
- Places virtual bid/ask quotes inside the spread using the requested hardcoded rule:
  - bid = best bid + 8.5% of the spread, rounded to the selected market's decimalPrecision (the example uses 4 decimals)
  - ask = best ask - 9.0% of the spread, rounded to the selected market tick
  - example: 0.6600 / 0.6800 -> 0.6617 / 0.6782
- PAPER quote size, starting virtual inventory and maximum inventory are configurable; the engine uses inventory skew and a hard inventory cap, not a routine stop-loss.
- PAPER cannot start until the WebSocket order-book feed is confirmed live; disconnects, 60-second feed silence and one-sided books stop it.
- Tracks virtual inventory, cash, maker fees, realized P&L and mark-to-market P&L.
- Includes unit tests for quote placement, fills, accounting, duplicate events and market switching.

## Maker-only execution policy (guard added; LIVE not implemented)

- The fail-closed `MakerOrderGuard` permits only `LIMIT` + `isPostOnly=true` orders with `feeRateBps=0`.
- A quote must be strictly inside the latest two-sided spread. A rejected post-only order must be repriced or skipped; it must never be resent with post-only disabled.
- MARKET and FAK orders are forbidden.
- This guard is a validation component only. The app still has no wallet authentication, EIP-712 signing, order POST/cancel implementation, or LIVE execution path. It does not place real orders.
- On-chain operations such as approvals or certain cancellations/redemptions can still require BNB gas. Zero maker trading fee does not mean every operation is cost-free.

## Important PAPER limitations

PAPER fills are estimates, not exchange-confirmed fills. The public match feed reports transaction-level amountFilled; it does not reliably allocate fills across multiple makers or reveal the hypothetical order's exact queue priority. The simulator therefore:
- ignores multi-maker events;
- only considers single-maker matches after quote placement, normalized to YES prices;
- only counts a trade-through strictly beyond the virtual quote as estimated evidence of a fill; exact-price matches are ignored because queue priority is unknown;
- caps buys at the configured inventory limit and sells at held inventory;
- labels every simulated fill as an estimate.

Maker BUY amounts are USDT in the signed order data, while maker SELL amounts are shares; the parser normalizes both to shares before using them.

This is useful for controlled paper evaluation, but it is not a faithful replay of Predict.fun's matching engine and must not be treated as proof of expected profitability.

Predict.fun's current API documentation states makerFeeBps is zero on every market. The app therefore uses 0 bps for maker fills; taker fees are not maker fees.

## Safety

- LIVE trading is OFF and no real order-submission path is included.
- The API key is held in app memory only; do not enter a seed phrase or private key.
- No VPN, proxy, or location restriction bypass is implemented.
- A successful CI build proves compilation and unit tests only; it does not prove installation or runtime behavior on a physical device.

## Build

```bash
gradle testDebugUnitTest assembleDebug
```

The debug APK is uploaded as the predictfun-mm-debug-apk workflow artifact.