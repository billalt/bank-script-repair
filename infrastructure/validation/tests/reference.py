"""Run the reviewed application-only reference through isolated C12 validation."""

import difflib, io, json, subprocess, tarfile, tempfile
from argparse import Namespace
from pathlib import Path
from worker import ROOT, SELECTOR_PROFILE, digest, validate

# This test control never enters the coding worker or the candidate database.
import argparse

parser = argparse.ArgumentParser()
parser.add_argument("manifest", type=Path)
parser.add_argument("java_image")
args = parser.parse_args()
manifest = args.manifest.resolve()
manifests = manifest.parent
manifest_sha = digest(manifest.read_bytes())
if manifest.stem != manifest_sha:
    parser.error("source manifest filename does not match its digest")
_, bundle, repository, revision = manifest.read_text().splitlines()[0].split("\t")
profile = json.loads(SELECTOR_PROFILE.read_bytes())
file = next(p.relative_to(ROOT).as_posix() for p in ROOT.glob("bank-scripts/mock-bank-v1/src/main/**/MockBankV1Login.java"))
original = subprocess.check_output(["git", "show", f"{revision}:{file}"]).decode()
repaired=original.replace('page.locator(V1Selectors.LOGIN_FORM)', 'page.locator("form#loginForm, form#sign-in-form")')
a=repaired.index('            Locator submit = reader.read(form.locator(V1Selectors.LOGIN_BUTTON)')
b=repaired.index('\n\n',a)
repaired=repaired[:a]+'''            boolean replacement = "sign-in-form".equals(form.getAttribute("id"));
            String submitSelector = replacement ? "button[type=submit]" : V1Selectors.LOGIN_BUTTON;
            String usernameSelector = replacement ? "input[type=text]" : V1Selectors.USERNAME;
            String passwordSelector = replacement ? "input[type=password]" : V1Selectors.PASSWORD;
            Locator submit = reader.read(form.locator(submitSelector), V1Selectors.LOGIN_BUTTON,
                    Function.identity());
            reader.fill(form.locator(usernameSelector), V1Selectors.USERNAME, config.username());
            reader.fill(form.locator(passwordSelector), V1Selectors.PASSWORD, config.password());'''+repaired[b:]
diff=f"diff --git a/{file} b/{file}\n"+''.join(difflib.unified_diff(original.splitlines(True),repaired.splitlines(True),fromfile=f"a/{file}",tofile=f"b/{file}"))
composite=diff+profile["diff"]
candidate=dict(version=1,source=dict(repository=repository,commit=revision,manifestSha256=manifest_sha,bundleDigest=bundle),
               files=[dict(path=file,originalSha256=digest(original.encode()),candidateSha256=digest(repaired.encode())),profile["file"]],
               diff=composite,diffSha256=digest(composite.encode()),applicationDiffSha256=digest(diff.encode()),
               validationProfileDigest=digest(SELECTOR_PROFILE.read_bytes()))
tag="c12-reference-bank:application-only"
with tempfile.TemporaryDirectory() as tmp:
    bank = subprocess.check_output(["git","archive",revision,"--","mock-bank/app","mock-bank/pyproject.toml","mock-bank/uv.lock"])
    with tarfile.open(fileobj=io.BytesIO(bank)) as archive:
        archive.extractall(tmp,filter="data")
    for relative in ("mock-bank/app/main.py","mock-bank/app/validation_layout.py","infrastructure/validation/bank.py"):
        dest=Path(tmp,relative)
        dest.parent.mkdir(parents=True,exist_ok=True)
        dest.write_bytes((ROOT/relative).read_bytes())
    subprocess.run(["docker","build","-f",str(ROOT/"infrastructure/validation/MockBank.Dockerfile"),"-t",tag,tmp],check=True)
result=validate(candidate,"SELECTOR",Namespace(repo=ROOT,manifests=manifests,repository=repository,
                bank_image=tag,java_image=args.java_image,seconds=350),print)
print(result)
assert result["code"]=="OK"
