"""QR pairing: payload text, the pure-Python QR encoder and the CLI output."""
from __future__ import annotations

import json
import re

from remotecontrol.__main__ import build_parser, cmd_pairing
from remotecontrol.qr import (
    lan_ipv4,
    make_qr_matrix,
    pairing_payload,
    render_qr,
)

HOST_A = "0011223344556677"
FAKE_MAC = "aabbccddeeff"
CODE = "123456"


def test_payload_text_and_normalization():
    text = pairing_payload(CODE, HOST_A, "192.168.1.20", 47800, 47822, FAKE_MAC)
    assert text == f"rc1:{CODE}:{HOST_A}:192.168.1.20:47800:47822:{FAKE_MAC}"
    # Spaces around values are stripped and hex fields become lowercase.
    clean = pairing_payload(
        " " + CODE + " ",
        HOST_A.upper(),
        " laptop.local ",
        47800,
        0,
        FAKE_MAC.upper(),
    )
    assert clean == f"rc1:{CODE}:{HOST_A}:laptop.local:47800:0:{FAKE_MAC}"
    # An empty MAC is allowed and leaves the last field empty.
    assert pairing_payload(CODE, HOST_A, "192.168.1.20", 47800, 47822).endswith(
        ":47822:"
    )


def test_bad_values_rejected():
    def bad(**kw):
        args = dict(code=CODE, host_id=HOST_A, address="10.0.0.2", port=47800,
                    helper_port=47822, mac="")
        args.update(kw)
        try:
            pairing_payload(**args)
        except ValueError:
            return True
        return False

    assert bad(code="12345")
    assert bad(code="a" * 65)
    assert bad(code="12 345")
    assert bad(code="12:345")
    assert bad(host_id="xyz")
    assert bad(host_id="00112233445566")
    assert bad(address="")
    assert bad(address="host:port")
    assert bad(address="a b")
    assert bad(port=0)
    assert bad(port=65536)
    assert bad(helper_port=-1)
    assert bad(helper_port=65536)
    assert bad(mac="aabbccddee")
    assert bad(mac="aabbccddeeff00")
    # A 64-character code with long names is too long for versions 1..6.
    assert bad(code="k" * 64, address="a" * 120)


def test_matrix_size_matches_version():
    # Versions 1..6 are 21, 25, 29, 33, 37 and 41 modules wide.
    for length, version in [(1, 1), (14, 1), (26, 2), (42, 3), (62, 4),
                            (106, 5), (134, 6)]:
        matrix = make_qr_matrix(b"a" * length)
        assert len(matrix) == 4 * version + 17
        assert all(len(row) == len(matrix) for row in matrix)


def test_matrix_has_three_finder_patterns():
    matrix = make_qr_matrix(pairing_payload(
        CODE, HOST_A, "192.168.1.20", 47800, 47822, FAKE_MAC
    ).encode("ascii"))
    size = len(matrix)
    finder = [
        "1111111",
        "1000001",
        "1011101",
        "1011101",
        "1011101",
        "1000001",
        "1111111",
    ]
    for oy, ox in [(0, 0), (0, size - 7), (size - 7, 0)]:
        for y in range(7):
            for x in range(7):
                assert matrix[oy + y][ox + x] == (finder[y][x] == "1")
    # The dark module is always set.
    assert matrix[size - 8][8] is True
    # The timing pattern alternates on row 6 and column 6.
    for i in range(8, size - 8):
        assert matrix[6][i] == (i % 2 == 0)
        assert matrix[i][6] == (i % 2 == 0)


def test_render_is_square_with_quiet_zone():
    text = pairing_payload(CODE, HOST_A, "192.168.1.20", 47800, 47822, FAKE_MAC)
    rendered = render_qr(text)
    lines = rendered.splitlines()
    size = len(make_qr_matrix(text.encode("ascii")))
    assert len(lines) == size + 8
    # Every line has the same number of module cells (dark or light escapes).
    counts = []
    for line in lines:
        cells = len(re.findall(r"\x1b\[4[07]m ", line))
        counts.append(cells)
    assert counts == [size + 8] * (size + 8)
    # Quiet zone rows are all light.
    assert "\x1b[40m" not in lines[0]
    assert "\x1b[40m" not in lines[-1]


def test_lan_ipv4_is_a_plain_address():
    ip = lan_ipv4("127.0.0.1")
    assert re.match(r"^[A-Za-z0-9.-]{1,253}$", ip)
    assert ":" not in ip
    text = pairing_payload(CODE, HOST_A, ip, 47800, 47822)
    assert re.match(r"^rc1:123456:0011223344556677:[A-Za-z0-9.-]+:47800:47822:$", text)


def test_pairing_cli_prints_qr(tmp_path, monkeypatch, capsys):
    monkeypatch.setenv("RC_PAIRING_FILE", str(tmp_path / "pairing.json"))
    monkeypatch.setattr("remotecontrol.__main__.lan_mac", lambda: FAKE_MAC)
    monkeypatch.setattr("remotecontrol.__main__.lan_ipv4", lambda: "192.168.1.20")
    args = build_parser().parse_args(["pairing", "--qr"])
    assert cmd_pairing(args) == 0
    out = capsys.readouterr().out
    line = [l for l in out.splitlines() if l.startswith("PAIRING ")][0]
    info = json.loads(line.split(" ", 1)[1])
    assert "[qr] scan with the phone app: 192.168.1.20:47800" in out
    expected = render_qr(pairing_payload(
        info["code"], info["host_id"], "192.168.1.20", 47800,
        info["helper_port"], FAKE_MAC,
    ))
    assert expected in out
    # --qr-port changes the address line, not the host output.
    args = build_parser().parse_args(["pairing", "--qr", "--qr-port", "47999"])
    assert cmd_pairing(args) == 0
    out = capsys.readouterr().out
    assert "[qr] scan with the phone app: 192.168.1.20:47999" in out
    # Without --qr there is no QR output.
    assert cmd_pairing(build_parser().parse_args(["pairing"])) == 0
    assert "[qr]" not in capsys.readouterr().out
    # A bad --qr-port is rejected.
    assert cmd_pairing(build_parser().parse_args(["pairing", "--qr", "--qr-port", "0"])) == 2
    assert "--qr-port must be 1..65535" in capsys.readouterr().out


def test_host_qr_flag_parses():
    args = build_parser().parse_args(["host", "--qr"])
    assert args.qr is True
    assert build_parser().parse_args(["host"]).qr is False
    assert build_parser().parse_args(["pairing"]).qr is False


def test_host_qr_uses_reachable_address(monkeypatch):
    from remotecontrol.__main__ import _qr_address, _qr_bind

    monkeypatch.setattr("remotecontrol.__main__.lan_ipv4", lambda: "192.168.1.20")
    # A loopback bind is not reachable from the phone: listen on all interfaces.
    assert _qr_bind("127.0.0.1") == "0.0.0.0"
    assert _qr_bind("0.0.0.0") == "0.0.0.0"
    # A specific interface address is kept as typed.
    assert _qr_bind("192.168.1.20") == "192.168.1.20"
    # The QR code carries the LAN address when bound to all interfaces.
    assert _qr_address("0.0.0.0") == "192.168.1.20"
    assert _qr_address("192.168.1.20") == "192.168.1.20"
