# Delta Exchange Liquidity Radar (Android starter)

A read-only Android market scanner using Delta Exchange India public market-data endpoints. No API key or exchange login is used.

## Current implementation
- Fetches perpetual-futures tickers dynamically from `/v2/tickers?contract_types=perpetual_futures`.
- Ranks the first 20 by the available ticker turnover field.
- Shows a selectable contract, 5m/15m/1h OHLC candles, basic trend/structure calculations, recent public trade delta estimate, L2 order-book level counts, and ATR-based illustrative risk/target levels.
- Refreshes public data approximately every 30 seconds while the app is open.
- Contains no order placement or account endpoints.

## Important limitations (do not treat estimates as exchange signals)
- The current `$2M` label is a requested threshold, but this starter ranks by the ticker's available 24-hour turnover field. It does **not yet enforce a true rolling 1-hour USD-volume threshold**. Field semantics vary by contract; validate units before using a threshold.
- Public REST trades are a recent sample, not a complete historical footprint. Delta sign and absorption are estimates, not proof of institutional activity.
- BSL/SSL are rolling recent candle highs/lows, not exchange-wide resting stop orders.
- L2 depth is a current snapshot, not a historical heatmap. A persistent heatmap needs a continuously running snapshot collector.
- Android push/background alerts, historical heatmap storage, full order-flow footprint visualization, and robust alert rules are not yet implemented in this starter.
- Verify the India API response fields against the current official docs. API field changes can require parser updates.

## Build APK from an Android phone (cloud build)
1. Download and extract this ZIP.
2. In your mobile browser, sign in to GitHub and create a new **private** repository.
3. Upload the extracted project files/folders to the repository (GitHub mobile web may be easier in desktop-site mode).
4. Open the repository's **Actions** tab and enable workflows if prompted.
5. Run **Build Android APK** using **Run workflow**, or push a commit to `main`.
6. Open the completed workflow run, open **Artifacts**, and download `Delta-Liquidity-Radar-debug`.
7. Extract the artifact ZIP on your phone, tap `app-debug.apk`, and allow installation from that source if Android asks.

## Requirements
- Android 8.0+ (API 26+)
- Internet access
- GitHub account for the cloud build

## Official API references
- https://docs.delta.exchange/
- https://api.india.delta.exchange/v2/tickers?contract_types=perpetual_futures
