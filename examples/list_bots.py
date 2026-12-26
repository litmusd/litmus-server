"""Example: generate server_pb2 beside this file as shown in the README."""

import importlib
import os
import socket
import struct

pb = importlib.import_module("litmus.server.v1.server_pb2")
header = struct.Struct("<IHBBI")


def send(stream, code, sequence, message):
    data = message.SerializeToString()
    stream.sendall(header.pack(len(data), code, 0, 1, sequence) + data)


def receive(reader, expected, sequence, response=True):
    while True:
        raw = reader.read(header.size)
        if len(raw) != header.size:
            raise EOFError("incomplete frame header")
        size, code, flags, version, seq = header.unpack(raw)
        if version != 1 or flags & 1 or size > 16 * 1024 * 1024:
            raise ValueError("unsupported frame")
        data = reader.read(size)
        if len(data) != size:
            raise EOFError("incomplete payload")
        if code == 3:
            raise RuntimeError(pb.ErrorPayload.FromString(data).message)
        if code == 4:
            raise EOFError("server stopping")
        if (code, seq, bool(flags & 2)) == (expected, sequence, response):
            return data


with socket.socket(socket.AF_UNIX) as sock, sock.makefile("rb") as reader:
    sock.settimeout(5)
    sock.connect(os.environ["LITMUS_SOCKET_PATH"])
    send(sock, 1, 1, pb.AuthRequest(protocol_version=1, token=os.environ["LITMUS_AUTH_TOKEN"]))
    receive(reader, 2, 1)
    receive(reader, 0x31, 0, response=False)
    send(sock, 0x12, 42, pb.BotListRequest())
    bots = pb.BotListResponse.FromString(receive(reader, 0x12, 42)).bots
    print([bot.name for bot in bots])
