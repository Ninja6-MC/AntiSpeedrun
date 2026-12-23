from pathlib import Path
import argparse
import contextlib
import copy
import hashlib
import importlib.util
import io
import json
import tempfile
import unittest

from test_release_candidate import write_jar


SCRIPT = Path(__file__).resolve().parents[1] / "release-distributors.py"
SPEC = importlib.util.spec_from_file_location("release_distributors", SCRIPT)
rd = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(rd)
rc = rd.candidate

SHA = "0123456789abcdef0123456789abcdef01234567"
NOTES = "### Added\n- Things.\n"
VERSIONS = ["1.21.4", "1.21.11", "26.2", "26.3", "26.4.1"]
ENV = {"MODRINTH_TOKEN": "m-token", "MODRINTH_PROJECT": "antispeedrun",
       "HANGAR_API_TOKEN": "h-token", "HANGAR_PROJECT": "AntiSpeedrun"}


def quiet(function, *args, **kwargs):
    with contextlib.redirect_stdout(io.StringIO()):
        return function(*args, **kwargs)


class Guard:
    """An upload guard that records each call and refuses when told to."""

    def __init__(self, refuse=None):
        self.calls = []
        self.refuse = refuse

    def __call__(self, name, version):
        self.calls.append((name, version))
        if self.refuse:
            raise rd.DistributorError(self.refuse)


class FakePublisher:
    """release-publisher.py's upload checks, without GitHub."""

    def __init__(self, error=None):
        self.error = error
        self.calls = []

    def refuse_reused_attestation(self, repository, tag, run_id, attempt):
        self.calls.append((repository, tag, run_id, attempt))
        if self.error:
            raise ValueError(self.error)


class FakeModrinth:
    """An in-memory Modrinth API that records every write."""

    def __init__(self):
        self.details = {"id": "AbCd1234", "slug": "antispeedrun"}
        self.game_versions = {"1.21.3", *VERSIONS, "26.4"}
        self.loaders = {"paper", "folia", "spigot"}
        self.public = True
        self.user_id = "user1"
        self.members_list = [{"user": {"id": "user1"}, "accepted": True, "permissions": 0b1111}]
        self.versions_by_id = {}
        self.blobs = {}
        self.uploads = []
        self.lose_response = False
        self.hide_from_listing = False
        self.serve = None

    def project(self, project, auth=True):
        if project not in self.details.values() or not (auth or self.public):
            return None
        return copy.deepcopy(self.details)

    def user(self):
        return {"id": self.user_id}

    def known_game_versions(self):
        return set(self.game_versions)

    def known_loaders(self):
        return set(self.loaders)

    def members(self, project_id):
        return copy.deepcopy(self.members_list)

    def versions(self, project_id):
        if self.hide_from_listing:
            return []
        return [copy.deepcopy(v) for v in self.versions_by_id.values() if v["project_id"] == project_id]

    def version_by_file(self, sha512):
        for version in self.versions_by_id.values():
            if any(f["hashes"]["sha512"] == sha512 for f in version["files"]):
                return copy.deepcopy(version)
        return None

    def public_version(self, version_id):
        version = self.versions_by_id.get(version_id)
        return copy.deepcopy(version) if self.public and version and version["status"] == "listed" else None

    def add(self, data, jar_bytes, filename):
        url = f"https://cdn.modrinth.invalid/{len(self.versions_by_id)}/{filename}"
        version = {key: data[key] for key in ("name", "version_number", "changelog", "game_versions",
                                              "version_type", "loaders", "status", "project_id")}
        version["id"] = f"v{len(self.versions_by_id)}"
        version["files"] = [{"filename": filename, "url": url,
                             "hashes": {"sha512": hashlib.sha512(jar_bytes).hexdigest()}}]
        self.versions_by_id[version["id"]] = version
        self.blobs[url] = jar_bytes
        return version

    def create_version(self, data, jar):
        self.uploads.append((copy.deepcopy(data), jar.read_bytes()))
        version = self.add(data, jar.read_bytes(), jar.name)
        if self.lose_response:
            raise rd.DistributorError("connection reset")
        return copy.deepcopy(version)

    def download(self, url):
        return self.serve if self.serve is not None else self.blobs[url]


class FakeHangar:
    """An in-memory Hangar API that records every write."""

    def __init__(self):
        self.details = {"id": 42, "namespace": {"owner": "Ninja6-MC", "slug": "AntiSpeedrun"},
                        "visibility": "public", "settings": {"tags": ["SUPPORTS_FOLIA"]}}
        self.channel_names = ["Release", "Alpha", "Beta"]
        self.platform_versions = {"PAPER": {"1.21", *VERSIONS, "26.4"}}
        self.review_versions = False
        self.allowed = True
        self.versions_by_name = {}
        self.blobs = {}
        self.uploads = []
        self.serve = None

    def project(self, slug, auth=True):
        if slug != self.details["namespace"]["slug"] or not (auth or self.details["visibility"] == "public"):
            return None
        return copy.deepcopy(self.details)

    def version_count(self, slug):
        return len(self.versions_by_name)

    def known_platform_versions(self, platform):
        return set(self.platform_versions.get(platform, ()))

    def channels(self, project_id):
        return [{"name": name, "projectId": project_id} for name in self.channel_names]

    def version(self, slug, name, auth=True):
        version = self.versions_by_name.get(name)
        if version is None or (not auth and version["visibility"] != "public"):
            return None
        return copy.deepcopy(version)

    def can_create_versions(self, project_id):
        return self.allowed

    def add(self, data, jar_bytes, filename):
        url = f"https://hangarcdn.invalid/{data['version']}/{filename}"
        self.blobs[url] = jar_bytes
        file_info = {"name": filename, "sizeBytes": len(jar_bytes),
                     "sha256Hash": hashlib.sha256(jar_bytes).hexdigest()}
        if self.details["visibility"] == "new":
            self.details["visibility"] = "public"
        visibility = "needsApproval" if self.review_versions else "public"
        version = {"name": data["version"], "visibility": visibility, "description": data["description"],
                   "channel": {"name": data["channel"]},
                   "platformDependencies": copy.deepcopy(data["platformDependencies"]),
                   "downloads": {platform: {"fileInfo": dict(file_info), "downloadUrl": url}
                                 for platform in data["files"][0]["platforms"]}}
        self.versions_by_name[data["version"]] = version
        return version

    def upload(self, slug, data, jar):
        self.uploads.append((copy.deepcopy(data), jar.read_bytes()))
        self.add(data, jar.read_bytes(), jar.name)
        return {"url": "https://hangar.invalid"}

    def download(self, url):
        return self.serve if self.serve is not None else self.blobs[url]


class Candidate(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)

    def candidate(self, tag="v1.0.0-alpha.1"):
        version = tag[1:]
        libs = self.root / "libs"
        libs.mkdir()
        write_jar(libs / f"AntiSpeedrun-{version}.jar", version)
        changelog = self.root / "CHANGELOG.md"
        changelog.write_text(f"## [Unreleased]\n\n## [{version}]\n\n{NOTES}", encoding="utf-8")
        self.directory = self.root / "candidate"
        common = dict(directory=str(self.directory), tag=tag, sha=SHA, run_id="7", attempt="1",
                      repository="Ninja6-MC/AntiSpeedrun")
        rc.create(argparse.Namespace(**common, jar_directory=str(libs), changelog=str(changelog)))
        receipts = self.root / "receipts"
        receipts.mkdir()
        for leg in rc.SERVER_LEGS:
            rc.receipt(argparse.Namespace(**common, leg=leg, output=str(receipts / f"{leg}.json")))
        evidence = self.root / "evidence.json"
        rc.evidence(argparse.Namespace(**common, receipts=str(receipts), output=str(evidence)))
        self.args = dict(common, evidence=str(evidence))
        self.manifest = rc.check_evidence(argparse.Namespace(**self.args))
        self.jar = self.directory / f"AntiSpeedrun-{version}.jar"
        return self.manifest

    def run_command(self, command, destination, environ=ENV, tag_commit=lambda tag: SHA, apis=None,
                    before_upload=None, **overrides):
        values = dict(dict(attested="true", publisher_run_id="900", publisher_attempt="1"), **self.args)
        args = argparse.Namespace(**dict(values, **overrides), command=command, destination=destination)
        if command == "publish" and before_upload is None:
            before_upload = Guard()
        return quiet(rd.run, args, environ=environ, tag_commit=tag_commit, apis=apis, before_upload=before_upload)


class EligibilityTest(unittest.TestCase):
    def test_only_alpha_beta_and_stable_from_major_one_are_distributed(self):
        cases = {
            "v0.1.0": False, "v0.2.0": False, "v0.2.0-alpha.1": False, "v0.9.9-beta.3": False,
            "v0.3.0-rc.1": False, "v1.0.0-rc.1": False,
            "v1.0.0-alpha.1": True, "v1.0.0-beta.2": True, "v1.0.0": True, "v2.1.3": True,
        }
        for tag, expected in cases.items():
            with self.subTest(tag=tag):
                self.assertIs(bool(rc.distribution(tag)), expected)

    def test_development_builds_are_refused_by_name(self):
        for tag in ("v0.1.0", "v0.2.0-beta.1"):
            with self.subTest(tag=tag):
                with self.assertRaisesRegex(rd.DistributorError, "development build.*never to Modrinth or Hangar"):
                    rd.refuse_ineligible(tag)
        with self.assertRaisesRegex(rd.DistributorError, "rc build"):
            rd.refuse_ineligible("v1.0.0-rc.1")


class CommandTest(Candidate):
    def test_development_tag_is_refused_before_configuration_or_candidate(self):
        self.args = dict(directory="missing", evidence="missing", tag="v0.2.0", sha=SHA, run_id="7",
                         attempt="1", repository="Ninja6-MC/AntiSpeedrun")
        for command in ("public", "preflight", "publish"):
            for destination in ("modrinth", "hangar"):
                with self.subTest(command=command, destination=destination):
                    with self.assertRaisesRegex(rd.DistributorError, "development build"):
                        self.run_command(command, destination, environ={})

    def test_missing_configuration_fails_closed(self):
        self.candidate()
        for destination, keys in rd.CONFIG.items():
            for key in keys:
                with self.subTest(destination=destination, key=key):
                    environ = dict(ENV, **{key: " "})
                    with self.assertRaisesRegex(rd.DistributorError, f"Missing {key}"):
                        self.run_command("publish", destination, environ=environ,
                                         apis={"modrinth": FakeModrinth(), "hangar": FakeHangar()})

    def test_moved_tag_or_other_commit_is_never_published(self):
        self.candidate()
        modrinth = FakeModrinth()
        with self.assertRaisesRegex(rd.DistributorError, "moved tag"):
            self.run_command("publish", "modrinth", tag_commit=lambda tag: "f" * 40, apis={"modrinth": modrinth})
        with self.assertRaises(ValueError):
            self.run_command("publish", "modrinth", sha="e" * 40, apis={"modrinth": modrinth})
        self.assertEqual(modrinth.uploads, [])

    def test_tampered_candidate_is_never_published(self):
        self.candidate()
        self.jar.write_bytes(self.jar.read_bytes() + b"\0")
        hangar = FakeHangar()
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            self.run_command("publish", "hangar", apis={"hangar": hangar})
        self.assertEqual(hangar.uploads, [])

    def test_both_destinations_publish_through_run(self):
        self.candidate("v1.0.0")
        modrinth, hangar = FakeModrinth(), FakeHangar()
        apis = {"modrinth": modrinth, "hangar": hangar}
        self.assertEqual(self.run_command("preflight", "modrinth", apis=apis), "absent")
        self.assertEqual(self.run_command("preflight", "hangar", apis=apis), "absent")
        self.assertEqual(self.run_command("publish", "modrinth", apis=apis), "complete")
        self.assertEqual(self.run_command("publish", "hangar", apis=apis), "complete")
        self.assertEqual(self.run_command("preflight", "modrinth", apis=apis), "complete")
        self.assertEqual(self.run_command("preflight", "hangar", apis=apis), "complete")
        self.assertEqual((len(modrinth.uploads), len(hangar.uploads)), (1, 1))


class ModrinthTest(Candidate):
    def publish(self, api, guard=None):
        return quiet(rd.modrinth_publish, api, self.manifest, "antispeedrun", self.directory, guard or Guard())

    def test_fresh_upload_carries_the_candidate_bytes_and_tag_metadata(self):
        for tag, version_type in (("v1.0.0-alpha.1", "alpha"), ("v1.0.0-beta.1", "beta"), ("v1.0.0", "release")):
            with self.subTest(tag=tag):
                self.setUp()
                self.candidate(tag)
                api = FakeModrinth()
                self.assertEqual(self.publish(api), "complete")
                [(data, sent)] = api.uploads
                self.assertEqual(sent, self.jar.read_bytes())
                self.assertEqual(data["version_type"], version_type)
                self.assertEqual(data["version_number"], tag[1:])
                self.assertEqual(data["loaders"], ["folia", "paper"])
                self.assertEqual(data["game_versions"], VERSIONS)
                self.assertEqual(data["changelog"], NOTES)
                self.assertEqual(data["project_id"], "AbCd1234")
                self.assertFalse(data["featured"])

    def test_retry_after_success_verifies_and_uploads_nothing(self):
        self.candidate()
        api = FakeModrinth()
        self.publish(api)
        self.assertEqual(self.publish(api), "complete")
        self.assertEqual(len(api.uploads), 1)

    def test_lost_upload_response_is_resumed_without_a_second_upload(self):
        self.candidate()
        api = FakeModrinth()
        api.lose_response = True
        with self.assertRaises(rd.DistributorError):
            self.publish(api)
        api.lose_response = False
        self.assertEqual(self.publish(api), "complete")
        self.assertEqual(len(api.uploads), 1)

    def test_candidate_bytes_hosted_but_unlisted_stop_the_run(self):
        self.candidate()
        api = FakeModrinth()
        self.publish(api)
        api.hide_from_listing = True
        with self.assertRaisesRegex(rd.DistributorError, "already on Modrinth"):
            self.publish(api)
        self.assertEqual(len(api.uploads), 1)

    def test_a_different_published_version_is_never_overwritten(self):
        cases = {
            "changelog": lambda v: v.update(changelog="Other notes"),
            "version_type": lambda v: v.update(version_type="release"),
            "game_versions": lambda v: v.update(game_versions=["1.21.4"]),
            "loaders": lambda v: v.update(loaders=["paper"]),
            "status": lambda v: v.update(status="draft"),
            "files": lambda v: v["files"][0]["hashes"].update(sha512="0" * 128),
        }
        for label, change in cases.items():
            with self.subTest(label):
                self.setUp()
                self.candidate()
                api = FakeModrinth()
                self.publish(api)
                change(next(iter(api.versions_by_id.values())))
                with self.assertRaisesRegex(rd.DistributorError, "not overwritten|identity|Modrinth"):
                    self.publish(api)
                self.assertEqual(len(api.uploads), 1)

    def test_a_foreign_version_with_the_same_number_is_never_overwritten(self):
        self.candidate()
        api = FakeModrinth()
        api.add(dict(name="AntiSpeedrun 1.0.0-alpha.1", version_number="1.0.0-alpha.1", changelog=NOTES,
                     game_versions=VERSIONS, version_type="alpha", loaders=["folia", "paper"], status="listed",
                     project_id="AbCd1234"), b"other bytes", self.jar.name)
        with self.assertRaisesRegex(rd.DistributorError, "files"):
            self.publish(api)
        self.assertEqual(api.uploads, [])

    def test_served_bytes_must_match_the_candidate(self):
        self.candidate()
        api = FakeModrinth()
        api.serve = b"tampered"
        with self.assertRaisesRegex(rd.DistributorError, "SHA-256"):
            self.publish(api)

    def test_first_release_to_a_draft_project_waits_for_review_then_completes(self):
        self.candidate()
        api = FakeModrinth()
        api.public = False
        self.assertEqual(quiet(rd.modrinth_preflight, api, self.manifest, "antispeedrun", self.directory), "absent")
        self.assertEqual(self.publish(api), "awaiting-review")
        self.assertEqual(self.publish(api), "awaiting-review")
        api.public = True
        self.assertEqual(self.publish(api), "complete")
        self.assertEqual(len(api.uploads), 1)

    def test_a_draft_project_still_never_takes_a_different_version(self):
        self.candidate()
        api = FakeModrinth()
        api.public = False
        self.publish(api)
        next(iter(api.versions_by_id.values()))["changelog"] = "Other"
        with self.assertRaisesRegex(rd.DistributorError, "changelog"):
            self.publish(api)
        self.assertEqual(len(api.uploads), 1)

    def test_preflight_rejects_versions_or_loaders_modrinth_does_not_know(self):
        self.candidate()
        for change in (lambda api: api.game_versions.discard("26.2"), lambda api: api.loaders.discard("folia")):
            api = FakeModrinth()
            change(api)
            with self.assertRaisesRegex(rd.DistributorError, "does not know"):
                quiet(rd.modrinth_preflight, api, self.manifest, "antispeedrun", self.directory)

    def test_preflight_requires_a_visible_project_and_upload_permission(self):
        self.candidate()
        with self.assertRaisesRegex(rd.DistributorError, "cannot see Modrinth project"):
            quiet(rd.modrinth_preflight, FakeModrinth(), self.manifest, "someone-else", self.directory)
        for members in ([], [{"user": {"id": "user1"}, "accepted": False, "permissions": 1}],
                        [{"user": {"id": "user1"}, "accepted": True, "permissions": 0b10}],
                        [{"user": {"id": "someone"}, "accepted": True, "permissions": 1}]):
            with self.subTest(members=members):
                api = FakeModrinth()
                api.members_list = members
                with self.assertRaisesRegex(rd.DistributorError, "cannot upload"):
                    quiet(rd.modrinth_preflight, api, self.manifest, "antispeedrun", self.directory)
        self.assertEqual(quiet(rd.modrinth_preflight, FakeModrinth(), self.manifest, "AbCd1234", self.directory),
                         "absent")


class HangarTest(Candidate):
    def publish(self, api, guard=None):
        return quiet(rd.hangar_publish, api, self.manifest, "AntiSpeedrun", self.directory, guard or Guard())

    def test_fresh_upload_carries_the_candidate_bytes_and_tag_metadata(self):
        for tag, channel in (("v1.0.0-alpha.1", "Alpha"), ("v1.0.0-beta.1", "Beta"), ("v1.0.0", "Release")):
            with self.subTest(tag=tag):
                self.setUp()
                self.candidate(tag)
                api = FakeHangar()
                self.assertEqual(self.publish(api), "complete")
                [(data, sent)] = api.uploads
                self.assertEqual(sent, self.jar.read_bytes())
                self.assertEqual(data["channel"], channel)
                self.assertEqual(data["version"], tag[1:])
                self.assertEqual(data["platformDependencies"], {"PAPER": VERSIONS})
                self.assertEqual(data["files"], [{"platforms": ["PAPER"]}])
                self.assertEqual(data["description"], NOTES)

    def test_retry_after_success_verifies_and_uploads_nothing(self):
        self.candidate()
        api = FakeHangar()
        self.publish(api)
        self.assertEqual(self.publish(api), "complete")
        self.assertEqual(len(api.uploads), 1)

    def test_a_different_published_version_is_never_overwritten(self):
        cases = {
            "channel": lambda v: v.update(channel={"name": "Release"}),
            "description": lambda v: v.update(description="Other"),
            "platform versions": lambda v: v.update(platformDependencies={"PAPER": ["1.21.4"]}),
            "PAPER file": lambda v: v["downloads"]["PAPER"]["fileInfo"].update(sha256Hash="0" * 64),
            "visibility": lambda v: v.update(visibility="softDelete"),
        }
        for label, change in cases.items():
            with self.subTest(label):
                self.setUp()
                self.candidate()
                api = FakeHangar()
                self.publish(api)
                change(api.versions_by_name["1.0.0-alpha.1"])
                with self.assertRaisesRegex(rd.DistributorError, label):
                    self.publish(api)
                self.assertEqual(len(api.uploads), 1)

    def test_served_bytes_must_match_the_candidate(self):
        self.candidate()
        api = FakeHangar()
        api.serve = b"tampered"
        with self.assertRaisesRegex(rd.DistributorError, "SHA-256"):
            self.publish(api)

    def test_first_release_to_a_new_project_publishes_it(self):
        self.candidate()
        api = FakeHangar()
        api.details["visibility"] = "new"
        self.assertEqual(quiet(rd.hangar_preflight, api, self.manifest, "AntiSpeedrun", self.directory), "absent")
        self.assertEqual(self.publish(api), "complete")
        self.assertEqual(api.details["visibility"], "public")
        self.assertEqual(len(api.uploads), 1)

    def test_a_version_held_for_review_waits_then_completes(self):
        self.candidate()
        api = FakeHangar()
        api.review_versions = True
        self.assertEqual(self.publish(api), "awaiting-review")
        api.versions_by_name["1.0.0-alpha.1"]["visibility"] = "public"
        self.assertEqual(self.publish(api), "complete")
        self.assertEqual(len(api.uploads), 1)

    def test_preflight_requires_visible_folia_project_channel_and_permission(self):
        self.candidate()
        older = FakeHangar()
        older.add({"version": "0.9.0", "description": "x", "channel": "Release",
                   "platformDependencies": {"PAPER": VERSIONS}, "files": [{"platforms": ["PAPER"]}]}, b"x", "a.jar")
        cases = {
            "has visibility needsChanges": lambda api: api.details.update(visibility="needsChanges"),
            "still new but already has other versions": lambda api: (api.versions_by_name.update(older.versions_by_name),
                                                               api.details.update(visibility="new")),
            "Supports Folia": lambda api: api.details["settings"].update(tags=[]),
            "no Alpha channel": lambda api: setattr(api, "channel_names", ["Release", "Beta"]),
            "does not know": lambda api: api.platform_versions["PAPER"].discard("1.21.11"),
            "cannot create versions": lambda api: setattr(api, "allowed", False),
        }
        for message, change in cases.items():
            with self.subTest(message):
                api = FakeHangar()
                change(api)
                with self.assertRaisesRegex(rd.DistributorError, message):
                    quiet(rd.hangar_preflight, api, self.manifest, "AntiSpeedrun", self.directory)
                self.assertEqual(api.uploads, [])
        with self.assertRaisesRegex(rd.DistributorError, "cannot see Hangar project"):
            quiet(rd.hangar_preflight, FakeHangar(), self.manifest, "Other", self.directory)


class FakeHttp:
    def __init__(self, responses):
        self.responses = list(responses)
        self.requests = []

    def request(self, method, url, headers=None, body=None, timeout=60):
        self.requests.append((method, url, headers or {}, body))
        return self.responses.pop(0)


class WireTest(Candidate):
    def test_modrinth_upload_sends_the_jar_bytes_unchanged(self):
        self.candidate()
        http = FakeHttp([(200, b'{"id": "v1"}')])
        rd.ModrinthApi("m-token", http).create_version({"version_number": "1.0.0-alpha.1"}, self.jar)
        method, url, headers, body = http.requests[0]
        self.assertEqual((method, url, headers["Authorization"]), ("POST", rd.MODRINTH + "/version", "m-token"))
        self.assertIn(b'name="data"', body)
        self.assertIn(b'name="jar"; filename="AntiSpeedrun-1.0.0-alpha.1.jar"', body)
        self.assertIn(b"\r\n\r\n" + self.jar.read_bytes() + b"\r\n", body)

    def test_hangar_authenticates_then_uploads_the_jar_bytes_unchanged(self):
        self.candidate()
        http = FakeHttp([(200, b'{"token": "jwt"}'), (200, b'{"url": "x"}')])
        rd.HangarApi("h-token", http).upload("AntiSpeedrun", {"version": "1.0.0-alpha.1"}, self.jar)
        (auth_method, auth_url, _, _), (method, url, headers, body) = http.requests
        self.assertEqual(auth_method, "POST")
        self.assertTrue(auth_url.startswith(rd.HANGAR + "/authenticate?apiKey=h-token"))
        self.assertEqual((method, url), ("POST", rd.HANGAR + "/projects/AntiSpeedrun/upload"))
        self.assertEqual(headers["Authorization"], "HangarAuth jwt")
        self.assertIn(b'name="versionUpload"', body)
        self.assertIn(b"\r\n\r\n" + self.jar.read_bytes() + b"\r\n", body)

    def test_not_found_is_absence_and_other_errors_stop(self):
        http = FakeHttp([(404, b""), (500, b"boom")])
        api = rd.ModrinthApi("m-token", http)
        self.assertIsNone(api.version_by_file("0" * 128))
        with self.assertRaisesRegex(rd.DistributorError, "HTTP 500"):
            api.version_by_file("0" * 128)
        self.assertEqual(json.loads(json.dumps(http.requests[0][2])), {"Authorization": "m-token"})

    def test_hangar_platform_versions_include_sub_versions(self):
        body = json.dumps([{"version": "26.2", "subVersions": []},
                           {"version": "1.21", "subVersions": ["1.21.11", "1.21.4"]}]).encode()
        http = FakeHttp([(200, body)])
        self.assertEqual(rd.HangarApi("h-token", http).known_platform_versions("PAPER"),
                         {"26.2", "1.21", "1.21.11", "1.21.4"})
        self.assertEqual(http.requests[0][1], rd.HANGAR + "/platforms/PAPER/versions")

    def test_failed_hangar_authentication_stops(self):
        with self.assertRaisesRegex(rd.DistributorError, "rejected HANGAR_API_TOKEN"):
            rd.HangarApi("bad", FakeHttp([(401, b"")])).version("AntiSpeedrun", "1.0.0")


class AttestationTest(Candidate):
    """N6-REL-05: an omitted version is not proof of absence."""

    APIS = {"modrinth": FakeModrinth, "hangar": FakeHangar}

    def test_absent_version_without_attestation_is_never_uploaded(self):
        self.candidate()
        for name, fake in self.APIS.items():
            with self.subTest(name):
                api = fake()
                publisher = FakePublisher()
                args = argparse.Namespace(**self.args, attested="false", publisher_run_id="900",
                                          publisher_attempt="1", command="publish", destination=name)
                with self.assertRaisesRegex(rd.DistributorError, f"{name}_absence_confirmed"):
                    self.run_command("publish", name, apis={name: api}, attested="false",
                                     before_upload=rd.upload_guard(args, publisher))
                self.assertEqual(api.uploads, [])
                self.assertEqual(publisher.calls, [])

    def test_attested_upload_runs_the_attempt_and_overlap_check_first(self):
        self.candidate()
        for name, fake in self.APIS.items():
            with self.subTest(name):
                api = fake()
                publisher = FakePublisher()
                args = argparse.Namespace(**self.args, attested="true", publisher_run_id="900",
                                          publisher_attempt="1", command="publish", destination=name)
                self.assertEqual(self.run_command("publish", name, apis={name: api},
                                                  before_upload=rd.upload_guard(args, publisher)), "complete")
                self.assertEqual(publisher.calls, [("Ninja6-MC/AntiSpeedrun", "v1.0.0-alpha.1", "900", "1")])
                self.assertEqual(len(api.uploads), 1)

    def test_reused_or_overlapping_attestation_stops_the_upload(self):
        self.candidate()
        for name, fake in self.APIS.items():
            for error in ("valid only on attempt 1", "for v1.0.0-alpha.1 is in_progress"):
                with self.subTest(name=name, error=error):
                    api = fake()
                    args = argparse.Namespace(**self.args, attested="true", publisher_run_id="900",
                                              publisher_attempt="2", command="publish", destination=name)
                    with self.assertRaisesRegex(ValueError, error):
                        self.run_command("publish", name, apis={name: api},
                                         before_upload=rd.upload_guard(args, FakePublisher(error)))
                    self.assertEqual(api.uploads, [])

    def test_a_present_version_is_verified_without_any_attestation(self):
        self.candidate()
        for name, fake in self.APIS.items():
            with self.subTest(name):
                api = fake()
                self.run_command("publish", name, apis={name: api})
                guard = Guard(refuse="must not be asked")
                self.assertEqual(self.run_command("publish", name, apis={name: api}, attested="false",
                                                  before_upload=guard), "complete")
                self.assertEqual(guard.calls, [])
                self.assertEqual(len(api.uploads), 1)

    def test_publish_refuses_to_run_without_an_upload_guard(self):
        self.candidate()
        args = argparse.Namespace(**self.args, attested="true", command="publish", destination="hangar")
        with self.assertRaisesRegex(rd.DistributorError, "upload guard"):
            quiet(rd.run, args, environ=ENV, tag_commit=lambda tag: SHA, apis={"hangar": FakeHangar()})


class CredentialsTest(Candidate):
    """What another destination's publish job checks: everything but the version."""

    def test_a_sibling_jobs_upload_or_a_cdn_failure_after_it_does_not_matter(self):
        self.candidate()
        for name, fake in (("modrinth", FakeModrinth), ("hangar", FakeHangar)):
            with self.subTest(name):
                api = fake()
                self.run_command("publish", name, apis={name: api})
                api.serve = b"cdn outage page"
                with self.assertRaisesRegex(rd.DistributorError, "SHA-256"):
                    self.run_command("preflight", name, apis={name: api})
                self.assertEqual(self.run_command("credentials", name, apis={name: api}), "ready")

    def test_a_sibling_first_upload_to_a_new_hangar_project_does_not_stop_it(self):
        self.candidate()
        api = FakeHangar()
        api.details["visibility"] = "new"
        api.add({"version": "1.0.0-alpha.1", "description": NOTES, "channel": "Alpha",
                 "platformDependencies": {"PAPER": VERSIONS}, "files": [{"platforms": ["PAPER"]}]}, b"x", "a.jar")
        api.details["visibility"] = "new"
        self.assertEqual(self.run_command("credentials", "hangar", apis={"hangar": api}), "ready")

    def test_a_new_hangar_project_holding_only_this_release_awaits_review(self):
        self.candidate()
        api = FakeHangar()
        api.details["visibility"] = "new"
        api.review_versions = True
        self.assertEqual(self.run_command("publish", "hangar", apis={"hangar": api}), "awaiting-review")
        api.details["visibility"] = "new"
        self.assertEqual(self.run_command("publish", "hangar", apis={"hangar": api}), "awaiting-review")
        self.assertEqual(len(api.uploads), 1)

    def test_credential_and_project_failures_still_stop_it(self):
        self.candidate()
        modrinth = FakeModrinth()
        modrinth.members_list = []
        with self.assertRaisesRegex(rd.DistributorError, "cannot upload"):
            self.run_command("credentials", "modrinth", apis={"modrinth": modrinth})
        hangar = FakeHangar()
        hangar.allowed = False
        with self.assertRaisesRegex(rd.DistributorError, "cannot create versions"):
            self.run_command("credentials", "hangar", apis={"hangar": hangar})
        with self.assertRaisesRegex(rd.DistributorError, "Missing MODRINTH_TOKEN"):
            self.run_command("credentials", "modrinth", environ=dict(ENV, MODRINTH_TOKEN=""),
                             apis={"modrinth": FakeModrinth()})


class PublicTest(Candidate):
    """The secret-free check in the publisher's plan job."""

    def public(self, name, api, attested, environ=None):
        environ = {"MODRINTH_PROJECT": "antispeedrun", "HANGAR_PROJECT": "AntiSpeedrun"} if environ is None else environ
        return self.run_command("public", name, environ=environ, apis={name: api}, attested=attested)

    def test_public_check_needs_only_the_project_variable(self):
        self.candidate()
        self.assertEqual(self.public("modrinth", FakeModrinth(), "true"), "absent")
        self.assertEqual(self.public("hangar", FakeHangar(), "true"), "absent")
        with self.assertRaisesRegex(rd.DistributorError, "Missing HANGAR_PROJECT"):
            self.public("hangar", FakeHangar(), "true", environ={})

    def test_not_publicly_complete_requires_an_attestation(self):
        self.candidate()
        hidden_modrinth = FakeModrinth()
        self.run_command("publish", "modrinth", apis={"modrinth": hidden_modrinth})
        hidden_modrinth.public = False
        held_hangar = FakeHangar()
        held_hangar.review_versions = True
        self.run_command("publish", "hangar", apis={"hangar": held_hangar})
        new_hangar = FakeHangar()
        new_hangar.details["visibility"] = "new"
        cases = {
            "modrinth absent": ("modrinth", FakeModrinth()),
            "modrinth hidden from signed-out lookups": ("modrinth", hidden_modrinth),
            "hangar absent": ("hangar", FakeHangar()),
            "hangar held for review": ("hangar", held_hangar),
            "hangar project still new": ("hangar", new_hangar),
        }
        for label, (name, api) in cases.items():
            with self.subTest(label):
                with self.assertRaisesRegex(rd.DistributorError, f"not publicly complete.*{name}_absence_confirmed"):
                    self.public(name, api, "false")

    def test_publicly_complete_needs_no_attestation(self):
        self.candidate()
        for name, api in (("modrinth", FakeModrinth()), ("hangar", FakeHangar())):
            with self.subTest(name):
                self.run_command("publish", name, apis={name: api})
                self.assertEqual(self.public(name, api, "false"), "complete")

    def test_a_public_version_that_differs_still_stops_the_run(self):
        self.candidate()
        api = FakeHangar()
        self.run_command("publish", "hangar", apis={"hangar": api})
        api.versions_by_name["1.0.0-alpha.1"]["description"] = "Other"
        with self.assertRaisesRegex(rd.DistributorError, "description"):
            self.public("hangar", api, "true")


class SignedOutWireTest(unittest.TestCase):
    def test_modrinth_without_a_token_sends_no_authorization(self):
        http = FakeHttp([(404, b"")])
        self.assertIsNone(rd.ModrinthApi(None, http).project("antispeedrun"))
        self.assertNotIn("Authorization", http.requests[0][2])

    def test_hangar_without_a_key_never_authenticates(self):
        http = FakeHttp([(404, b"")])
        self.assertIsNone(rd.HangarApi(None, http).version("AntiSpeedrun", "1.0.0"))
        [(method, url, headers, _)] = http.requests
        self.assertEqual(method, "GET")
        self.assertNotIn("authenticate", url)
        self.assertNotIn("Authorization", headers)


if __name__ == "__main__":
    unittest.main()
