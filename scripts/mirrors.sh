#!/usr/bin/env bash
# Common Chinese mirrors for Homebrew / pip / npm.
# Source this file, or let ~/.zshrc source it.

export HOMEBREW_NO_AUTO_UPDATE=1
export HOMEBREW_NO_ANALYTICS=1
export HOMEBREW_NO_INSTALL_CLEANUP=1

# Formula metadata: USTC has the complete formula.jws.json.
export HOMEBREW_API_DOMAIN="${HOMEBREW_API_DOMAIN:-https://mirrors.ustc.edu.cn/homebrew-bottles/api}"

# Primary bottle mirror: Tsinghua. Others are fallbacks.
export HOMEBREW_BOTTLE_DOMAIN="${HOMEBREW_BOTTLE_DOMAIN:-https://mirrors.tuna.tsinghua.edu.cn/homebrew-bottles}"

export HOMEBREW_BREW_GIT_REMOTE="${HOMEBREW_BREW_GIT_REMOTE:-https://mirrors.tuna.tsinghua.edu.cn/git/homebrew/brew.git}"
export HOMEBREW_CORE_GIT_REMOTE="${HOMEBREW_CORE_GIT_REMOTE:-https://mirrors.tuna.tsinghua.edu.cn/git/homebrew/homebrew-core.git}"

HOMEBREW_BOTTLE_MIRRORS=(
  "https://mirrors.tuna.tsinghua.edu.cn/homebrew-bottles"
  "https://mirrors.bfsu.edu.cn/homebrew-bottles"
  "https://mirrors.cernet.edu.cn/homebrew-bottles"
  "https://mirrors.sjtug.sjtu.edu.cn/homebrew-bottles"
  "https://mirrors.ustc.edu.cn/homebrew-bottles"
  "https://mirrors.aliyun.com/homebrew/homebrew-bottles"
)

# Try each bottle mirror until one succeeds.
brew_install() {
  local mirror
  for mirror in "${HOMEBREW_BOTTLE_MIRRORS[@]}"; do
    export HOMEBREW_BOTTLE_DOMAIN="$mirror"
    echo ">> brew install $* via $mirror"
    if brew install "$@"; then
      return 0
    fi
    echo "!! mirror failed: $mirror"
  done
  return 1
}

# pip: Aliyun primary; USTC / Tencent / Huawei are fallbacks.
#   https://pypi.mirrors.ustc.edu.cn/simple/
#   https://mirrors.cloud.tencent.com/pypi/simple/
#   https://mirrors.huaweicloud.com/repository/pypi/simple/
export PIP_INDEX_URL="${PIP_INDEX_URL:-https://mirrors.aliyun.com/pypi/simple/}"
export PIP_TRUSTED_HOST="${PIP_TRUSTED_HOST:-mirrors.aliyun.com}"

# npm / pnpm
export NPM_CONFIG_REGISTRY="${NPM_CONFIG_REGISTRY:-https://registry.npmmirror.com}"
