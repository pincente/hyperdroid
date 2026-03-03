# llama.cpp In HyperDroid VM: Feasibility Notes

## Short Answer

- `llama.cpp` in a HyperDroid AVF VM can be **near-native for CPU inference**.
- `llama.cpp` in this VM cannot reliably get **native device GPU/NPU passthrough** today from app-level APIs.

## Why CPU Near-Native Is Realistic

- HyperDroid uses AVF with KVM acceleration (`README.md`).
- `VirtualMachineConfig` supports host-like CPU topology and memory sizing.
- AVF also exposes performance hints (`setShouldBoostUclamp`, `setShouldUseHugepages`) that are now enabled best-effort in `VMEngine`.

## Why Device-Native GPU/NPU Is Not (Yet) Realistic

- AVF device assignment currently requires platform/host configuration and CLI flow; AOSP docs explicitly note no client API path in Android V docs (`docs/device_assignment.md` in AOSP Virtualization module).
- Even though `VirtualMachineCustomImageConfig` has `GpuConfig`, this is virtual GPU plumbing (virgl/gfxstream), not guaranteed direct access to phone GPU compute/NPU drivers in guest userspace.
- `llama.cpp` VirtGPU backend is still marked as under development and depends on host/hypervisor/APIR patches (`docs/backend/VirtGPU.md`).

## Practical Path For This Project

1. Target CPU-first `llama.cpp` in guest (reliable path).
2. Max VM resources (cores + RAM) and keep model storage local to VM disk.
3. Benchmark host vs guest and decide if delta is acceptable.
4. If GPU is mandatory, run inference on host Android process and expose it to VM over network/vsock API.

## Implemented In This Repo

- VM creation now includes `LLM Performance Mode`.
  - Enables AVF scheduler and hugepage hints (`setShouldBoostUclamp`, `setShouldUseHugepages`) when available.
- Settings now include an experimental **Host LLM Bridge**.
  - VM calls bridge on `http://<AVF host ip>:<port>`.
  - Bridge proxies to a host-side OpenAI-compatible endpoint (for example `llama-server` in Termux).
  - Bridge supports optional bearer auth on both inbound VM requests and outbound upstream requests.

## Host + VM Bridge Runbook

### 1) Run llama-server on host Android side

Example in Termux:

```bash
./llama-server -m /data/data/com.termux/files/home/models/model.gguf --host 127.0.0.1 --port 8080
```

### 2) Configure HyperDroid bridge

In HyperDroid Settings:

1. Enable `Host LLM Bridge`.
2. Set `Upstream URL` to `http://127.0.0.1:8080`.
3. Keep or regenerate the bridge bearer token.
4. Note the shown `AVF host IP`.

### 3) Call from VM

```bash
HOST_IP="<shown in HyperDroid Settings>"
BRIDGE_PORT="11434"
TOKEN="<bridge token>"

curl -s "http://${HOST_IP}:${BRIDGE_PORT}/health"

curl -s "http://${HOST_IP}:${BRIDGE_PORT}/v1/chat/completions" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Content-Type: application/json" \
  -d '{
    "model": "local",
    "messages": [{"role":"user","content":"Write a haiku about AVF."}]
  }'
```

Current bridge prototype is non-streaming and closes each HTTP connection after response.

## Suggested Benchmark Procedure

Inside VM:

```bash
git clone https://github.com/ggml-org/llama.cpp
cd llama.cpp
cmake -B build -DGGML_NATIVE=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build -j
./build/bin/llama-bench -m /path/to/model.gguf -p 512 -n 128 -t 8
```

On host Android shell (same device, outside VM) run equivalent `llama-bench` binary/model settings and compare tokens/s.

If guest performance is within your target band (for example, >=85-90% of host CPU path), proceed with VM deployment.
