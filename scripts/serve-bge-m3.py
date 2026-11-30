#!/usr/bin/env python3
"""Serve dense embeddings from a verified local BAAI/bge-m3 checkpoint."""

import argparse
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import sys
from threading import Lock

REVISION = '5617a9f61b028005a4858fdac845db406aefb181'
DIMENSION = 1024
# SHA-256 of each input file in the pinned Hugging Face snapshot.
FILES = {
    '1_Pooling/config.json': 'e54c164a07274f2eb45bb724f54a79d1efcc90c41573887cd9a29aeee0597352',
    'config.json': '26159e7ad065073448460117eb24b7a4572f6f4e78eadff65dc0a11c052449fa',
    'tokenizer_config.json': 'a62b2b6784f990259fddef5f16388693a8043be4f69179e6a5257eeb3f9abac4',
    'special_tokens_map.json': '8c785abebea9ae3257b61681b4e6fd8365ceafde980c21970d001e834cf10835',
    'sentencepiece.bpe.model': 'cfc8146abe2a0488e9e2a0c56de7952f7c11ab059eca145a0a727afce0db2865',
    'tokenizer.json': '21106b6d7dab2952c1d496fb21d5dc9db75c28ed361a05f5020bbba27810dd08',
    'pytorch_model.bin': 'b5e0ce3470abf5ef3831aa1bd5553b486803e83251590ab7ff35a117cf6aad38',
}


def verify(directory):
    for name, expected in FILES.items():
        with (directory / name).open('rb') as stream:
            if hashlib.file_digest(stream, 'sha256').hexdigest() != expected:
                raise ValueError(f'模型文件与版本 {REVISION} 不匹配：{name}')


class Encoder:
    def __init__(self, directory, device):
        import torch
        from transformers import AutoModel, AutoTokenizer

        self.torch = torch
        if device == 'auto':
            device = 'cuda' if torch.cuda.is_available() else ('mps' if torch.backends.mps.is_available() else 'cpu')
        self.device = torch.device(device)
        dtype = torch.float16 if device in {'cuda', 'mps'} else torch.float32
        self.tokenizer = AutoTokenizer.from_pretrained(directory, local_files_only=True)
        self.model, info = AutoModel.from_pretrained(directory, local_files_only=True, weights_only=True,
                                                      use_safetensors=False, dtype=dtype, output_loading_info=True)
        if (any('pooler' not in str(key) for key in info.get('missing_keys', []))
                or info.get('mismatched_keys') or info.get('error_msgs')):
            raise ValueError('模型权重与编码器不匹配')
        self.model.eval().to(self.device)
        self.lock = Lock()
        self.health = {'model': 'BAAI/bge-m3', 'revision': REVISION, 'device': device, 'dimension': DIMENSION}
        # Warm the encoder before accepting a query with a short client deadline.
        probe, = self.encode(['视频时间轴'])
        if len(probe) != DIMENSION or not 0.999 < sum(v * v for v in probe) < 1.001:
            raise ValueError('向量维度或归一化校验失败')

    def encode(self, texts):
        rows = []
        with self.lock, self.torch.inference_mode():
            for i in range(0, len(texts), 8):
                tokens = self.tokenizer(texts[i:i + 8], padding=True, truncation=True,
                                        max_length=4096, return_tensors='pt')
                hidden = self.model(**tokens.to(self.device)).last_hidden_state
                cls = self.torch.nn.functional.normalize(hidden[:, 0].float(), p=2, dim=1)
                rows.extend(cls.cpu().tolist())
        return rows


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, status, payload):
        body = json.dumps(payload, ensure_ascii=False, allow_nan=False, separators=(',', ':')).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json; charset=utf-8')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == '/health':
            return self.reply(200, self.server.encoder.health)
        self.reply(404, {'error': '未知路径'})

    def do_POST(self):
        if self.path != '/v1/embeddings':
            return self.reply(404, {'error': '未知路径'})
        try:
            length = int(self.headers['Content-Length'])
            if not 0 < length <= 1024 ** 2:
                raise ValueError()
            request = json.loads(self.rfile.read(length))
            texts = request['input']
            if isinstance(texts, str):
                texts = [texts]
            if request['model'] not in ('bge-m3', 'BAAI/bge-m3') or not isinstance(texts, list) or not 0 < len(texts) <= 256:
                raise ValueError()
            if not all(isinstance(t, str) and 0 < len(t) <= 16384 for t in texts):
                raise ValueError()
        except (KeyError, TypeError, ValueError):
            return self.reply(400, {'error': '向量请求格式无效'})
        try:
            vectors = self.server.encoder.encode(texts)
            data = [{'object': 'embedding', 'index': i, 'embedding': row} for i, row in enumerate(vectors)]
            self.reply(200, {'object': 'list', 'model': 'bge-m3', 'data': data})
        except (BrokenPipeError, ConnectionResetError):
            pass
        except (RuntimeError, ValueError) as error:
            print(f'推理失败：{type(error).__name__}', file=sys.stderr)
            self.reply(500, {'error': '向量推理失败'})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--model-dir', required=True, type=Path, help='已下载的官方模型快照目录')
    parser.add_argument('--port', type=int, default=19434)
    parser.add_argument('--device', choices=['auto', 'cpu', 'mps', 'cuda'], default='auto')
    args = parser.parse_args()
    if not 1 <= args.port <= 65535:
        parser.error('--port 须为 1 至 65535')
    if sys.version_info < (3, 11):
        parser.error('需要 Python 3.11 或以上版本')
    try:
        verify(args.model_dir)
        encoder = Encoder(args.model_dir, args.device)
        with ThreadingHTTPServer(('127.0.0.1', args.port), Handler) as server:
            server.encoder = encoder
            print(f'http://127.0.0.1:{args.port}/v1  {json.dumps(encoder.health)}', flush=True)
            server.serve_forever()
    except ImportError as error:
        parser.exit(1, f'缺少推理依赖，请按 docs/local-bge-m3.md 安装。{error}\n')
    except (OSError, ValueError, RuntimeError) as error:
        parser.exit(1, f'{error}\n')
    except KeyboardInterrupt:
        pass


if __name__ == '__main__':
    main()
