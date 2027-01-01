# Page Load Group for JMeter

[![Build](https://github.com/DavBox/jmeter-page-load-group/actions/workflows/build.yml/badge.svg)](https://github.com/DavBox/jmeter-page-load-group/actions/workflows/build.yml)

A JMeter logic controller that sends its requests **in parallel, the way a browser loads a page**,
and reports:

- **every request on its own**, as a normal top-level sample, and
- **one page sample**, named after the controller, timed like a page load.

It builds on the [BlazeMeter HTTP Plugin](https://github.com/Blazemeter/jmeter-http-plugin)
(`bzm - HTTP Sampler`, HTTP/1.1, HTTP/2 and HTTP/3), which must be installed. Both are available in
JMeter's Plugins Manager (see [Usage](#usage)).

![Page Load Group settings in JMeter](docs/screenshot.png)

## Why

The usual ways to run requests in parallel in JMeter each lose something in the report:

| Approach | Page time | Individual requests |
|---|---|---|
| `bzm - HTTP Async Controller`, Generate Parent Sample **on** | ✅ slowest request | nested as sub-results, which many tools drop (OctoPerf, most backend listeners) |
| `bzm - HTTP Async Controller`, Generate Parent Sample **off** | ❌ none | ✅ |
| Either one wrapped in a Transaction Controller | ❌ *sum* of the requests, not the slowest | ✅ |
| jmeter-plugins *Parallel Controller* | same nesting/summing problems | depends on the tool |

The usual workaround is a script step before and a Dummy Sampler after every group. Page Load
Group does that work itself.

## What it reports

For a page with three requests taking 1 s, 2 s and 3 s:

```
label                            elapsed  message
Home page   (Page Load Group)    3 012    Number of samples in transaction : 3, number of failing samples : 0
Home page - request 1s           1 004
Home page - request 2s           2 007
Home page - request 3s           3 009
```

- The page sample is flagged as a **transaction**, with the same response message as JMeter's
  Transaction Controller, so the JMeter HTML dashboard and the summariser treat it as one and don't
  count it as an extra request.
- If any request in the group fails (including its assertions), the page sample fails.
- If an error or a logical action (*Start Next Thread Loop*, ...) ends the iteration during the
  group, the group is reported with what it collected, like a Transaction Controller. The same goes
  for a failed request that stops the thread or the test (*Stop Thread*, *Stop Test*).
- When the test ends right after a group's last response, the group is still reported. A group the
  end of the test **cut short** (some requests never sent, or abandoned because of *Stop* or *Stop
  Test Now*) is not reported, since its time would only describe part of it.
- The page sample goes to the listeners that cover the controller, including any placed directly
  under it, but not to a listener placed under one of its requests.
- Inside a Transaction Controller with **Generate parent sample**, JMeter nests the requests under
  the transaction. The page sample is still a row of its own.

## Settings

| Setting | Values |
|---|---|
| **Group time** | **First request sent → last response received (browser page load)** (default): the wall-clock time of the whole group, as a browser measures a page load. It is a few milliseconds longer than the slowest request, because the requests are sent one after another, a few milliseconds apart. <br> **Slowest request**: exactly the response time of the slowest request in the group. |
| **Limit max number of parallel executions** | Off by default. When on, **one request more than *Max parallel*** can be in flight: with 1, two at once; with 6, seven. This comes from the BlazeMeter controller, and `bzm - HTTP Async Controller` does the same (plugin 3.2.1). To allow *N* at once, enter *N* − 1; the lowest the settings accept is 1. *Max parallel* also takes a variable or function, such as `${__P(parallel,5)}`. |

In a `.jmx` the group time is stored as
`<stringProp name="PageLoadGroup.timing">SLOWEST_REQUEST</stringProp>`. Without it, the default
applies.

## Usage

1. In JMeter, open **Options → Plugins Manager → Available Plugins**, search for **Page Load
   Group**, tick it and click **Apply Changes and Restart JMeter**. The Plugins Manager also
   installs the **BlazeMeter - HTTP Plugin**, which Page Load Group is built on.

   Without the Plugins Manager: install the BlazeMeter - HTTP Plugin, version **3.2.1** (the
   version this was built and tested against), copy `jmeter-page-load-group-<version>.jar` from
   the [releases](https://github.com/DavBox/jmeter-page-load-group/releases) into
   `<JMETER_HOME>/lib/ext`, and restart JMeter. Page Load Group does not appear in JMeter's menus
   without the BlazeMeter plugin.
2. Right-click a Thread Group → **Add → Logic Controller → Page Load Group**, name it after the page
   or step, and put the `bzm - HTTP Sampler`s that load together **directly** under it.

### What can go inside a Page Load Group

Only `bzm - HTTP Sampler`s that are **direct children** of the group run in parallel (a limit of
the BlazeMeter controller). Everything else works, but acts as described below. Each row was checked
with [`src/test/jmeter/mixed-children-test.jmx`](src/test/jmeter/mixed-children-test.jmx).

| Inside the group | What happens |
|---|---|
| `bzm - HTTP Sampler`s (direct children) | Run in parallel. |
| Config elements (HTTP Header Manager, ...) | Apply to every request of the group, as usual. |
| Assertions on a request | Run on that request's response. A failed assertion fails the request and the page. |
| Extractors on a request | Work, but the value is **only available after the group**. A sibling request in the same group that uses it starts at the same time, before the value exists: it fails (`${var}` is sent as is) or, from the second iteration on, silently uses the previous iteration's value. Put dependent requests in a later group. |
| Another sampler (JSR223, standard *HTTP Request*, Debug, ...) | Acts as a **barrier**: it waits for the parallel requests above it to finish, runs on its own, then the requests below it start in parallel. It counts in the page sample, both in its time and its number of samples. |
| Timers | Apply before **each** request is sent, so the requests start one timer delay apart instead of together, and the page time grows accordingly. Keep think-times outside the group. |
| A nested Transaction Controller (or any other controller) | Acts as a barrier, like another sampler, and the requests inside it run **one after another**. Its own transaction sample is reported as usual and not counted in the page's number of samples. |
| A nested Page Load Group | Acts as a barrier; its requests run in parallel and it reports its own page sample. The outer page covers both. Useful for a page that loads in stages. |

For a page, put its `bzm - HTTP Sampler`s directly in the group with any config elements and
assertions they need, and keep think-times and requests that depend on a response from this page in
the next step.

If the test ends while a group holding nested controllers is running, that group's page sample is
not reported, because the plugin cannot tell whether every request had been sent.

### OctoPerf

Upload the jar to the project's **Files**. OctoPerf installs the BlazeMeter HTTP Plugin by itself
when a script uses its samplers. Import the `.jmx`: the controller and its requests appear as
Generic Actions. In the report's Results Tree the page is a row of its own with each request nested
under it with its own times. The requests-only Results Table lists just the requests, because the
page is reported as a transaction and not as a hit.

Measured on OctoPerf (2-minute run, requests of 1 s, 2 s and 3 s, 38 pages, default group time):

| Row | Count | Avg (ms) | p90 (ms) |
|---|---|---|---|
| Page | 38 | 3 148 | 3 152 |
| request 1 s | 38 | 1 148 | 1 150 |
| request 2 s | 38 | 2 146 | 2 147 |
| request 3 s | 38 | 3 146 | 3 150 |

## Building

Requires Java 17+ and Maven.

```bash
mkdir -p lib
curl -L -o lib/jmeter-bzm-http2-3.2.1.jar \
  https://github.com/Blazemeter/jmeter-http-plugin/releases/download/v3.2.1/jmeter-bzm-http2-3.2.1.jar
mvn package
```

The jar is written to `target/`. The BlazeMeter plugin is not on Maven Central, hence the manual
download into `lib/` (not committed).

GitHub Actions ([`.github/workflows/build.yml`](.github/workflows/build.yml)) builds every push to
`main` and every pull request on Java 17 and 21. It downloads the BlazeMeter jar the same way,
checks its SHA-256, and keeps the built jar as a downloadable artifact of the run.

Two test plans run against `https://httpbingo.org`:

- `src/test/jmeter/local-test.jmx`: both group timings, a failing group, and a group cut by the end
  of a timed test.
- `src/test/jmeter/mixed-children-test.jmx`: config elements, assertions, extractors, other
  samplers, timers and nested controllers inside a group.

To run one against a JMeter that doesn't have the jars installed:

```bash
jmeter -n -t src/test/jmeter/mixed-children-test.jmx -l results.csv \
  -Juser.classpath="lib/jmeter-bzm-http2-3.2.1.jar:target/jmeter-page-load-group-0.1.3.jar"
```

## Compatibility

- Apache JMeter 5.6.3, Java 17+ (tested on Java 21).
- BlazeMeter HTTP Plugin 3.2.1. Page Load Group extends the BlazeMeter controller, so a future
  version of that plugin may need a rebuild.
- The jar's manifest sets `JMeter-Skip-Class-Scanning: true`, so JMeter 5.6+ doesn't search it when
  looking up functions and other services (the plugin has none), and doesn't log a "Consider exposing
  JMeter plugins via META-INF/services" note for it. The Add menu still finds Page Load Group as
  before.

## Changes

- **0.1.3**:
  - The page sample is no longer missing when the controller is directly under a Transaction
    Controller with *Generate parent sample*.
  - A failed page is reported when the failure stops the thread or the test.
  - A page interrupted by *Stop* or *Stop Test Now* is no longer reported as a successful page.
  - The page sample's timestamp is right with `sampleresult.timestamp.start=false`.
  - The page sample no longer reaches a listener placed under just one request.
  - *Max parallel* keeps a variable or function instead of replacing it with the default.
  - The README now says that *Max parallel* allows one request more than the number set.
- **0.1.2**: The description at the top of the settings no longer gets cut off in a narrow
  window.
- **0.1.1**: JMeter no longer searches the jar for services at startup (see Compatibility). No
  change in behaviour.
- **0.1.0**: First release.

## License

Apache License 2.0.
