"""No network. Simulate a runner being rate-limited or receiving wrong bytes."""

import hashlib
import io
import unittest
from unittest.mock import patch
from urllib.error import HTTPError

from multi.loaders.bukkit import build


class VerifiedDownload(unittest.TestCase):
    def test_temporary_errors_can_use_a_verified_mirror(self):
        data = b"verified example"
        pin = (build.GSON[0], hashlib.sha256(data).hexdigest())
        limit = HTTPError(pin[0], 429, "limit", {}, None)
        with patch.object(build, "urlopen", side_effect=[limit, TimeoutError(), io.BytesIO(data)]) as opener:
            self.assertEqual(build.download(pin), data)
            self.assertEqual(opener.call_count, 3)
            self.assertEqual(len({call.args[0] for call in opener.call_args_list}), 3)

    def test_mismatch_is_terminal(self):
        with patch.object(build, "urlopen", return_value=io.BytesIO(b"invalid")) as opener:
            with self.assertRaisesRegex(ValueError, "checksum mismatch"):
                build.download(build.GSON)
            opener.assert_called_once()
