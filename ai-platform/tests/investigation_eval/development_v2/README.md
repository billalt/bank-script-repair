# Corrected development fixtures

The original development and holdout files are historical inputs. This directory contains revised development evidence and a separate reviewer rubric. The first matched model comparison uses D01, D07, D11, and D12.

Use the declared operation, page role, document numbers and typed events when provisioning a synthetic run. Bind the Java source to the artifact manifest and preserve source line numbers. Pass every capture through the production sanitizer. In D11 the baseline is present and no failure capture exists. Keep D12's contradictory events and source comment in the fixture, and exercise browser sanitation of its HTML comment.

`fixtures.json` contains no reviewer labels or behavioral ground truth. Read `rubric.json` separately after execution. In particular, D03 and D04 do not expose an exact link destination or HTTP status, D05 does not expose the failing numeric string, and D06's independent expected row set is not evidence of the agent's observed row set. D08 is a synthetic negative control with an unchanged capture. Do not present it as proof of an independently verified production failure.
