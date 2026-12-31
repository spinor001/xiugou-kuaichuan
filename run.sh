#!/bin/sh
set -eu
cd "$(dirname "$0")"
if [ ! -f .venv/.ready ] || ! cmp -s requirements.txt .venv/.ready; then
  python3 -m venv --without-pip .venv
  if ! .venv/bin/python -m pip --version >/dev/null 2>&1; then
    if ! .venv/bin/python -m ensurepip; then
      wheel=".venv/pip-26.3.1-py3-none-any.whl"
      curl -fL https://files.pythonhosted.org/packages/81/58/267b69da183283de67d6f1567dca30b7725f556a5a96451a096e426097e4/pip-26.3.1-py3-none-any.whl -o "$wheel"
      echo "5a08f47025d7d2502ca1434017098ba9ad26ab253cbfde8065aa4accc0d22afb  $wheel" | sha256sum -c -
      PYTHONPATH="$wheel" .venv/bin/python -m pip install --no-index --force-reinstall "$wheel"
    fi
  fi
  .venv/bin/python -m pip install -r requirements.txt
  cp requirements.txt .venv/.ready
fi
# Some system Pythons are newer than available libtorrent wheels. Keep
# classic BT usable, or use a separate interpreter for the streaming worker.
if [ -z "${XG_BT_PYTHON:-}" ] && [ ! -x .deps/bt-python/bin/python ] &&
   ! cmp -s requirements-bt.txt .venv/.bt-ready; then
  if .venv/bin/python -m pip install --only-binary=:all: -r requirements-bt.txt; then
    cp requirements-bt.txt .venv/.bt-ready
  else
    echo "未安装 libtorrent，仍可用普通 BT。可用 XG_BT_PYTHON 指定独立环境。" >&2
  fi
fi
exec .venv/bin/python app.py "$@"
