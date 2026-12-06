from base64 import b64decode
from hashlib import sha256
from html.parser import HTMLParser
import re


STRUCTURAL_DOMAIN = b"ngwi-html-structure-v1\n"
SOURCE_PATH = r"(?:[A-Za-z0-9_][-A-Za-z0-9_.]{0,63}/){0,16}src/main/java/(?:[A-Za-z0-9_][-A-Za-z0-9_.]{0,63}/){0,16}[A-Za-z0-9_][-A-Za-z0-9_\.]{0,63}\.java"


class InvalidEvidence(Exception):
    pass


def digest(data):
    return sha256(data).hexdigest()


def decode(raw, bound):
    if not isinstance(raw, str) or len(raw) > 4 * ((bound + 2) // 3):
        raise InvalidEvidence
    data = b64decode(raw, validate=True)
    if not 1 <= len(data) <= bound:
        raise InvalidEvidence
    return data


def html(packet, key):
    pin = packet["input"][key]
    data = decode(packet[key], 128 * 1024)
    if (len(data) != pin["byteLength"] or digest(data) != pin["contentSha256"]
            or digest(STRUCTURAL_DOMAIN + data) != pin["structuralSha256"]
            or not data.isascii() or any(byte < 32 or byte > 126 for byte in data)):
        raise InvalidEvidence
    return data.decode("ascii")


class LocatorEvidence(HTMLParser):
    """Only reviewed locator occurrences enter the prompt. Page text and other attributes stay local."""

    def __init__(self, old_id, new_id, tag):
        super().__init__(convert_charrefs=False)
        self.locators = {old_id: ["site", 0, 0], new_id: ["replacement", 0, 0]}
        self.tag = tag

    def handle_starttag(self, tag, attrs):
        for name, value in attrs:
            if name == "id" and value in self.locators:
                entry = self.locators[value]
                entry[1] += 1
                entry[2] += tag == self.tag

    def summary(self):
        return {name: {"occurrences": count, "approved_tag_occurrences": matches}
                for name, count, matches in self.locators.values()}


def verify(packet):
    try:
        return _verify(packet)
    except (ValueError, TypeError, KeyError, IndexError, AttributeError) as error:
        raise InvalidEvidence from error


def locator_scope(pair, verified_line, allowed):
    if allowed:
        return {"state": "ELIGIBLE", "limitations": []}
    if verified_line and pair == (1, 1, 0, 0, 1, 1, 0, 0):
        return {"state": "UNCHANGED", "limitations": []}
    limits = []
    if not verified_line:
        limits.append("SOURCE_SITE_UNVERIFIED")
    for label, count, on_role, expected in (
        ("BASELINE_SITE", pair[0], pair[1], 1),
        ("BASELINE_REPLACEMENT", pair[2], pair[3], 0),
        ("FAILURE_SITE", pair[4], pair[5], 0),
        ("FAILURE_REPLACEMENT", pair[6], pair[7], 1),
    ):
        if count != expected:
            limits.append(label + "_COUNT")
        if count != on_role:
            limits.append(label + "_ROLE")
    return {"state": "UNRESOLVED", "limitations": limits}


def _verify(packet):
    pins = packet["input"]
    failure, baseline = pins["failure"], pins["baseline"]
    identity = ("bankId", "scriptVersion", "artifactDigest")
    if (pins["schemaVersion"] != 1 or not pins["activationEpoch"] >= 1
            or failure["outcome"] != "FAILURE" or baseline["outcome"] != "SUCCESS"
            or any(failure["run"][field] != baseline["run"][field] for field in identity)
            or any(failure[field] != baseline[field] for field in ("operation", "pageRole"))
            or (baseline["observedSecond"], baseline["observedNano"]) >= (failure["observedSecond"], failure["observedNano"])
            or pins["failureContext"]["category"] != "LAYOUT_CANDIDATE"
            or pins["failureContext"]["reason"] != "SELECTOR_MISMATCH"
            or pins["failureContext"]["operation"] != failure["operation"]):
        raise InvalidEvidence
    source_ref = pins["source"]
    manifest = decode(packet["manifest"], 8192)
    rows = manifest.decode("ascii").splitlines()
    if (digest(manifest) != source_ref["manifestSha256"]
            or failure["run"]["artifactDigest"] != source_ref["bundleDigest"]
            or rows[0] != "\t".join(["source-v1", source_ref["bundleDigest"], source_ref["repository"], source_ref["commit"]])
            or not 2 <= len(rows) <= 9):
        raise InvalidEvidence
    paths = {}
    for line in rows[1:]:
        path, sha, size = line.split("\t")
        if path in paths or not re.fullmatch("[a-f0-9]{64}", sha) or not re.fullmatch("[1-9][0-9]{0,5}", size):
            raise InvalidEvidence
        paths[path] = (sha, int(size))
    path = packet["path"]
    source = decode(packet["source"], 256 * 1024)
    if (sum(size for _, size in paths.values()) > 256 * 1024 or not re.fullmatch(SOURCE_PATH, path)
            or paths.get(path) != (digest(source), len(source)) or packet["sourceDigest"] != digest(source)):
        raise InvalidEvidence
    old_id, new_id, tag = (packet[name] for name in ("oldId", "newId", "tag"))
    if (old_id == new_id or any(not re.fullmatch("[A-Za-z][A-Za-z0-9_-]{0,63}", value)
                               or value.lower().startswith("ngwi-alias-") for value in (old_id, new_id))
            or not re.fullmatch("[a-z][a-z0-9-]{0,15}", tag)):
        raise InvalidEvidence
    number = packet["line"]
    policy = "\t".join([failure["run"]["bankId"], source_ref["bundleDigest"], source_ref["manifestSha256"],
                         failure["operation"], failure["pageRole"], pins["failureContext"]["step"],
                         path, str(number), old_id, new_id, tag])
    policy_digest = digest(policy.encode("ascii"))
    view = digest(("repair-view-v1\n" + packet["inputDigest"] + "\n" + policy_digest).encode("ascii"))
    if policy_digest != packet["policyDigest"] or view != packet["viewDigest"]:
        raise InvalidEvidence

    observed = {}
    for key in ("baseline", "failure"):
        parser = LocatorEvidence(old_id, new_id, tag)
        parser.feed(html(packet, key))
        parser.close()
        observed[key] = parser.summary()

    lines = source.decode("utf-8").split("\n")
    old = re.escape(old_id)
    literal_line = (r'[ \t]*(?:(?:public |private |protected )?static final String [A-Z][A-Z0-9_]{0,63} = "#'
                    + old + r'";|(?:return |(?:var|Locator) [A-Za-z][A-Za-z0-9_]{0,63} = )?page\.locator\("#'
                    + old + r'"\);)')
    verified_line = (type(number) is int and 1 <= number < len(lines) and len(lines[number - 1]) <= 1024
                     and re.fullmatch(literal_line, lines[number - 1]) is not None)
    pair = tuple(summary[locator][kind] for summary in (observed["baseline"], observed["failure"])
                 for locator in ("site", "replacement") for kind in ("occurrences", "approved_tag_occurrences"))
    allowed = verified_line and pair == (1, 1, 0, 0, 0, 0, 1, 1)
    if type(packet["repairable"]) is not bool or allowed != packet["repairable"]:
        raise InvalidEvidence
    # The model receives only counts and an opaque locator shape. Exact source and selector values stay in the worker.
    observed["source"] = {"site": "site", "line": number, "verified_locator_literal": verified_line,
                          "form": "java-selector-constant" if verified_line and "static final String" in lines[number - 1]
                          else "java-page-locator" if verified_line else "unverified"}
    for role in ("baseline", "failure"):
        normalization = pins.get(role + "Normalization") or {}
        status = normalization.get("status")
        observed[role]["normalization"] = status if status in (
            "KNOWN", "UNSUPPORTED", "ANCHOR_MISSING", "AMBIGUOUS", "LIMIT") else "UNKNOWN"
    observed["reviewed_locator"] = locator_scope(pair, verified_line, allowed)
    return view, observed, allowed
