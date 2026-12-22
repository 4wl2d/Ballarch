# Mappings to protocols, registers and screens

This page applies [section 7](ballarch.md#7-calls) of the specification; where they differ, section 7 counts.

## What an adapter reports

An adapter makes one attempt and reports *happened*, *will not happen*, *not this time* or *silence* ([section 7](ballarch.md#7-calls)).
"Not this time" needs proof that this attempt had no effect: nothing was sent, or the target says so. The rest is silence.

| An adapter MUST | Because |
|---|---|
| Turn off retries, also in its library | The machine cannot count hidden attempts |
| Pass on the key of the call, never make one | A new key is a new effect |
| Match each answer to its attempt | From an earlier attempt, only *happened* counts |
| Look once more before reporting silence | Interrupts get lost |
| Read the evidence before a reset | A reset erases it |
| Not take "busy", "do not retry" or "cancel accepted" for proof | They say nothing about this attempt |

| Property | A port MUST |
|---|---|
| target | Name what the request changes, such as one URL or register, not the host |
| `keyFor` | Promise no more than the target publishes, and 0 if final refusals are not kept |
| `linger` | Cover all that can hold a request: libraries, gateways, queues, controllers |
| `lookup` | Say *no* only when no attempt can still arrive |

## Services

\*: only if the service documents that nothing was applied.

| Report | HTTP | gRPC | MCP `tools/call` |
|---|---|---|---|
| Happened | 2xx except 202 | `OK` | Complete result without `isError` |
| Will not happen | 422 for a reused key; other 4xx\* | `INVALID_ARGUMENT`, `NOT_FOUND`, `FAILED_PRECONDITION`, `OUT_OF_RANGE`\* | Error −32602; `isError`\* |
| Not this time | No connection; HTTP/2 `REFUSED_STREAM`, or a stream after `GOAWAY`'s last [1]; 429 or 503\* | `ABORTED`\* | No connection |
| Silence | 409 for a key in progress [2]; 5xx; time-out; lost connection; 202 [5], with its status link for `lookup` | All others: `DEADLINE_EXCEEDED` can follow a success [3], `UNAVAILABLE` a sent request [4] | Other errors; time-out |

- After silence, 412, `ALREADY_EXISTS`, or 404 for a `DELETE` can be the work of an earlier attempt.
- With a key, a 4xx from before the service looks at the key (such as 400 for a missing field, 401, 403 or 429) is *not this time*, because
  it says nothing about an earlier attempt.
- MCP `input_required` continues the attempt.

| Request | Access | Send again |
|---|---|---|
| `GET`, `HEAD`; tool with `readOnlyHint: true` | `read` | Yes |
| `PUT`, `DELETE`; tool with `idempotentHint: true` | `set` | If nobody else writes. HTTP always allows it [6] |
| `PUT` with `If-Match` | `set` | Yes if a tag never comes back, as with a version number: after another change it gets 412. A hash of the content can come back; then only if nobody else writes |
| `POST` documented as safe to repeat and in any order | `merge` | If others only merge |
| `POST` documented as safe to repeat only | `set` | If nobody else writes |
| `POST`, `PATCH` with `Idempotency-Key` [2]; tool with a documented key | `update` | With the key, within `keyFor` |
| Other `POST`, `PATCH` and tools | `update` | No |

MCP annotations count only from a trusted server [7].

## Answering a request

| Answer of the machine | HTTP |
|---|---|
| Reply | 200, or 201 with `Location` |
| Reply, and a call is open or ended with `Unknown` | 202 with a status link, never 5xx |
| Refusal | 409 if the state forbids it, otherwise 422 or another 4xx |
| The key came with another input | 422 [2] |
| Too many steps are open | 503 with `Retry-After` |
| The step failed | 500; say that nothing changed |

Publish how long you keep answers to keys.

## Registers

| Register | Access | Send again |
|---|---|---|
| Read and write, written whole | `set` | If nobody else writes |
| Write 1 to set | `merge` | If nothing clears bits |
| Write 1 to clear | `update` | No: it may clear a new event |
| Clear on read, FIFO, start bit, pulse, program or erase of flash | `update` | No |
| NVMe doorbell | `update` | No: the same value twice is an error [8] |

## Buses

For writes. A `read` that ends in silence is `NotDone`.

| Report | AXI [9] | PCIe | NVMe [8] | CAN | I2C on Linux [10] |
|---|---|---|---|---|---|
| Happened | `OKAY` of a write that is not bufferable (`AWCACHE` 0b0000 or 0b0010); `EXOKAY` if exclusive | | Status 0 | Answer of the receiver | All messages executed |
| Will not happen | `UNSUPPORTED`; `OKAY` if exclusive and its exclusive read got `EXOKAY` ([9], A6.3.4) | | | | `EINVAL` |
| Not this time | `DEFER` | Not yet visible to the device | Doorbell not written | Not requested | `ESHUTDOWN`; `ENXIO` for a single message, only if the driver returns it for the address alone |
| Silence | `SLVERR`, `DECERR`, `TRANSFAULT`, no response | Completion time-out or error; reads of all ones [11]; reset | Any other status, abort, reset, lost connection | Sent without an answer; canceled; bus-off | `EAGAIN`, `EBUSY`, `EIO`, `EPROTO`, `ETIMEDOUT`, otherwise `ENXIO` |
| `lookup` | Read back | Read from the device | Poll the completion queue, then read back | Ask the receiver | Read back |

- AXI: once `VALID` is high, a request cannot be withdrawn, so without a response, reading back never proves *no*. `SLVERR` and `DECERR`
  leave open what was written ([9], A2.3.1, A3.3.1).
- AXI: a bufferable or cacheable write can get `OKAY` from an intermediate point before the device has it ([9], A4.2.1). Count that as
  silence. Reading back settles it only for Device memory, where a read has to come from the final destination (A4.3.1).
- PCI: a memory write gets no completion; a later read from the device shows that it arrived [12].
- NVMe: `DNR` does not prove that nothing was written. An aborted command, or one on a lost connection, may have run ([8], figure 95, 5.1,
  3.3.2.4). With an enabled volatile write cache, status 0 does not survive a power loss. If the effect has to, write with FUA or send a
  Flush, and report *happened* only when that has completed ([8], 5.27.1.4, 7.1).
- CAN: if the last bit of a frame is disturbed, receivers take it and the sender repeats it, so commands need a key ([13], part A, 4). One
  CAN FD controller sent frames after confirming their cancellation [14].
- I2C cannot report how many bytes arrived before a missing acknowledgment [15], and some drivers (i2c-imx, i2c-stm32f7) return `ENXIO` for
  a data byte too.

## Screens

| State | Say | Offer |
|---|---|---|
| Call open | Placing your order | Nothing |
| `Done` | Order placed | The order |
| `NotDone` | Nothing was ordered, and why | Order again, with a new key |
| `Unknown`, still within `keyFor` of the first call | It may have been placed | Try again, with the same key |
| `Unknown`, otherwise | We are checking. Do not order again | Help from a person |
| Several calls: some `Done`, some `NotDone` | Which ones | Undo or complete |
| Several calls: any open or `Unknown` | What is known | No new start |

`Unknown` never looks like a failure.

## Sources

Read on 2026-12-22.

1. [RFC 9113, 8.7](https://www.rfc-editor.org/rfc/rfc9113#section-8.7)
2. [Idempotency-Key, Internet-Draft 09, 2026-11-21, 2.3 to 2.7](https://datatracker.ietf.org/doc/html/draft-ietf-httpapi-idempotency-key-header-09)
3. [gRPC, status codes](https://grpc.io/docs/guides/status-codes/)
4. [gRPC, which codes the library generates](https://github.com/grpc/grpc/blob/master/doc/statuscodes.md)
5. [RFC 9110, 15.3.3](https://www.rfc-editor.org/rfc/rfc9110#section-15.3.3)
6. [RFC 9110, 9.2.2](https://www.rfc-editor.org/rfc/rfc9110#section-9.2.2)
7. [MCP 2026-07-28, tools](https://modelcontextprotocol.io/specification/2026-07-28/server/tools) and
   [`ToolAnnotations`](https://modelcontextprotocol.io/specification/2026-07-28/schema#toolannotations)
8. [NVM Express Base Specification 2.0e](https://nvmexpress.org/wp-content/uploads/NVM-Express-Base-Specification-2.0e-2024.07.29-Ratified.pdf);
   doorbell: figure 150
9. [Arm IHI 0022, AMBA AXI, issue L](https://documentation-service.arm.com/static/68b03beb01ae952d9559f9eb)
10. [Linux, I2C fault codes](https://docs.kernel.org/i2c/fault-codes.html)
11. [Linux, PCI error recovery](https://docs.kernel.org/PCI/pci-error-recovery.html)
12. [Linux, device I/O](https://docs.kernel.org/driver-api/device-io.html)
13. [Bosch, CAN Specification 2.0, 1991](https://customdesignspros.github.io/wp-content/uploads/CAN-specification.pdf) (copy)
14. [Microchip, SAMA5D2 SiP erratum 7.13](https://onlinedocs.microchip.com/oxy/GUID-50F0C55A-4A91-4D93-850D-260E874AEBB3-en-US-9/GUID-C02B5019-9536-43EE-BCA4-AA8D209A1A80.html)
15. [Linux, `i2c_transfer`](https://github.com/torvalds/linux/blob/master/drivers/i2c/i2c-core-base.c)
