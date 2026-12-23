# Synthetic desktop peer for the lab transport (no Android/video assertions).
import hashlib, pathlib, socket, ssl, struct, subprocess, sys, time, os
lab, java, tmp, asset = map(pathlib.Path, sys.argv[1:5])
token = (tmp/"token.bin").read_bytes()
pem = ssl.DER_cert_to_PEM_cert((tmp/"sync-leader.cer").read_bytes())
ctx = ssl.create_default_context(cadata=pem)
ctx.check_hostname = True
env = dict(os.environ, AMP_PROBE_STORE_PASSWORD=(tmp/"pass.txt").read_text())
for mode in ("cold", "seek", "wrong", "late", "cut"):
    proc = subprocess.Popen([str(java),"-cp",str(lab),"WindowsSyncLeader",str(tmp/"leader.p12"),
              str(tmp/"token.bin"),str(asset),mode,"900"], stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env, text=True)
    start=time.monotonic()
    try:
        while True:
            try:
                raw=socket.create_connection(("127.0.0.1",18763),timeout=0.3)
                break
            except OSError:
                if time.monotonic()-start>5: raise
                time.sleep(.05)
        with ctx.wrap_socket(raw, server_hostname="127.0.0.1") as peer, peer.makefile("rwb") as inp:
            def write(b): inp.write(b); inp.flush()
            def exact(n):
                b=inp.read(n)
                if b is None or len(b)!=n: raise EOFError("lab transport")
                return b
            write(struct.pack("!I",0x41565031)+token)
            assert struct.unpack("!q",exact(8))[0]>0
            for i in range(1,37):
                t1=time.monotonic_ns()
                write(struct.pack("!iQ",i,t1))
                seq,echo,t2,t3=struct.unpack("!iQQQ",exact(28))
                assert seq==i and echo==t1 and t3>=t2
            sha,seek=exact(64),struct.unpack("!q",exact(8))[0]
            if mode=="wrong":
                assert sha!=hashlib.sha256(asset.read_bytes()).hexdigest().encode()
                write(b"\x00")
            else:
                assert sha==hashlib.sha256(asset.read_bytes()).hexdigest().encode()
                assert seek==(2200 if mode=="seek" else 0)
                write(b"\x01"+struct.pack("!q",15))
                exact(8)
                if mode!="late":
                    write(b"\x01")
                    if mode=="cut":
                        assert inp.read(1)==b""
                    else:
                        write(struct.pack("!qqqq",15500,30000000,550000,seek))
        stdout,stderr=proc.communicate(timeout=7)
        if proc.returncode: raise RuntimeError(stdout+"\n"+stderr)
        print(mode+": TLS + matching protocol fixture PASS")
    finally:
        if proc.poll() is None: proc.terminate()