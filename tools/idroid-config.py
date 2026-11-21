#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The iDroid build configuration: Kconfig, config/idroid.config, config/options.toml.

tools/menuconfig.sh edits config/idroid.config with the Linux kernel's
menuconfig. This tool reads it with Kconfig, the menu, and config/options.toml,
what each option puts in the image (docs/build-config.md), and checks that the
three agree: the configuration holds every option the menu shows, each choice
has its one answer, and each chosen option's directories and applications
exist, privileged where options.toml says so and ordinary where it does not.

  check                     the checks alone, and what the configuration chooses
  overlay-excludes          the overlay directories of the options not chosen
  repositories              the chosen options' repositories and their pinned commits
  pin NAME                  pins repository NAME at its current HEAD (pin/repositories.toml)
  kernel-fragment           the kernel configuration lines the chosen options need
  generate --aosp-source D  writes vendor/idroid/config/options.mk (the packages and
                            the ahead-of-time list) and build-config.txt; with
                            --kernel-artifact, checks the kernel's configuration

Kconfig is read in the subset the menu uses: menu, choice, config with bool,
default, depends on (symbols joined by && and negated with !) and help.
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
import tomllib
from dataclasses import dataclass, field
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]


class ConfigError(Exception):
    pass


@dataclass
class Symbol:
    name: str
    depends: list[str] = field(default_factory=list)
    default_y: bool = False
    choice: "Choice | None" = None


@dataclass
class Choice:
    prompt: str
    depends: list[str] = field(default_factory=list)
    default: str | None = None
    members: list[str] = field(default_factory=list)


@dataclass
class Menu:
    symbols: dict[str, Symbol]
    choices: list[Choice]


def _depends(expression: str, source: str) -> list[str]:
    terms = [term.strip() for term in expression.split("&&")]
    for term in terms:
        if not re.fullmatch(r"!?[A-Z0-9_]+", term):
            raise ConfigError(f"{source}: 'depends on {expression}' is not a conjunction of symbols")
    return terms


def read_kconfig(path: Path) -> Menu:
    symbols: dict[str, Symbol] = {}
    choices: list[Choice] = []
    choice: Choice | None = None
    current: Symbol | Choice | None = None
    # Help text runs while lines are blank or indented deeper than "help".
    help_indent: int | None = None
    for number, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        source = f"{path.name}:{number}"
        indent = len(raw.expandtabs(8)) - len(raw.expandtabs(8).lstrip())
        if help_indent is not None:
            if not raw.strip() or indent > help_indent:
                continue
            help_indent = None
        line = "" if raw.lstrip().startswith("#") else raw.rstrip()
        if not line.strip():
            continue
        words = line.split(None, 1)
        keyword, rest = words[0], (words[1] if len(words) > 1 else "")
        if keyword == "mainmenu" or keyword == "menu" or keyword == "endmenu" or keyword == "comment":
            current = None
        elif keyword == "choice":
            choice = Choice(prompt="")
            choices.append(choice)
            current = choice
        elif keyword == "endchoice":
            if choice is None:
                raise ConfigError(f"{source}: endchoice without choice")
            choice = None
            current = None
        elif keyword == "config":
            name = rest.strip()
            if not re.fullmatch(r"[A-Z0-9_]+", name) or name in symbols:
                raise ConfigError(f"{source}: config {name!r} is not a new symbol")
            symbol = Symbol(name=name, choice=choice)
            symbols[name] = symbol
            if choice is not None:
                choice.members.append(name)
            current = symbol
        elif keyword == "prompt" and isinstance(current, Choice):
            current.prompt = rest.strip().strip('"')
        elif keyword == "bool":
            pass
        elif keyword == "default" and current is not None:
            value = rest.strip()
            if isinstance(current, Choice):
                current.default = value
            else:
                current.default_y = value == "y"
        elif keyword == "depends" and current is not None:
            if not rest.startswith("on "):
                raise ConfigError(f"{source}: depends without on")
            current.depends += _depends(rest[3:].strip(), source)
        elif keyword in ("help", "---help---"):
            help_indent = indent
        else:
            raise ConfigError(f"{source}: {keyword!r} is outside the subset this tool reads")
    if choice is not None:
        raise ConfigError(f"{path.name}: a choice has no endchoice")
    for one in choices:
        if not one.members:
            raise ConfigError(f"{path.name}: the choice {one.prompt!r} has no options")
        if one.default is not None and one.default not in one.members:
            raise ConfigError(f"{path.name}: the choice {one.prompt!r} defaults to {one.default}, not one of its options")
        for name in one.members:
            symbols[name].depends = one.depends + symbols[name].depends
    for symbol in symbols.values():
        for term in symbol.depends:
            if term.lstrip("!") not in symbols:
                raise ConfigError(f"{path.name}: {symbol.name} depends on {term}, which is not a symbol")
    return Menu(symbols=symbols, choices=choices)


def read_config(path: Path) -> dict[str, bool]:
    """CONFIG_X=y and '# CONFIG_X is not set' lines; anything else is refused."""
    values: dict[str, bool] = {}
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if match := re.fullmatch(r"CONFIG_([A-Z0-9_]+)=y", line):
            values[match.group(1)] = True
        elif match := re.fullmatch(r"# CONFIG_([A-Z0-9_]+) is not set", line):
            values[match.group(1)] = False
        elif line.startswith("#") or not line.strip():
            continue
        else:
            raise ConfigError(f"{path.name}:{number}: {line!r} is not a bool option")
    return values


def active(menu: Menu, values: dict[str, bool], name: str) -> bool:
    """Whether the menu shows the option: every symbol it depends on holds."""
    for term in menu.symbols[name].depends:
        wanted = not term.startswith("!")
        if values.get(term.lstrip("!"), False) != wanted:
            return False
    return True


def chosen(menu: Menu, values: dict[str, bool]) -> list[str]:
    """The options the configuration turns on, after checking it against the menu."""
    stale = [name for name in values if name not in menu.symbols]
    if stale:
        raise ConfigError(f"the configuration sets options the menu no longer has: {', '.join(stale)}")
    for name in menu.symbols:
        if active(menu, values, name) and name not in values:
            raise ConfigError(f"the configuration predates the option {name}: run tools/menuconfig.sh --olddefconfig")
        if values.get(name) and not active(menu, values, name):
            raise ConfigError(f"{name} is on although the options it depends on are not")
    for choice in menu.choices:
        on = [name for name in choice.members if values.get(name)]
        shown = active(menu, values, choice.members[0])
        if shown and len(on) != 1:
            raise ConfigError(f"the choice {choice.prompt!r} needs exactly one of {', '.join(choice.members)}, not {on or 'none'}")
    return [name for name in menu.symbols if values.get(name)]


@dataclass
class Effects:
    overlay: list[str]
    priv_apps: list[str]
    apps: list[str]
    packages: list[str]
    kernel: list[str]
    repositories: list[str] = field(default_factory=list)


FIELDS = ("overlay", "priv_apps", "apps", "packages", "kernel", "repositories")


def read_options(path: Path, menu: Menu) -> dict[str, Effects]:
    with path.open("rb") as stream:
        document = tomllib.load(stream)
    unknown = set(document) - {"option"}
    if unknown:
        raise ConfigError(f"{path.name}: unknown tables {', '.join(sorted(unknown))}")
    options: dict[str, Effects] = {}
    for name, table in document.get("option", {}).items():
        if name not in menu.symbols:
            raise ConfigError(f"{path.name}: option.{name} is not in Kconfig")
        extra = set(table) - set(FIELDS)
        if extra:
            raise ConfigError(f"{path.name}: option.{name} has unknown fields {', '.join(sorted(extra))}")
        effects = Effects(*(list(table.get(key, [])) for key in FIELDS))
        for line in effects.kernel:
            if not re.fullmatch(r"CONFIG_[A-Z0-9_]+=(y|m|\".*\"|[0-9]+)|# CONFIG_[A-Z0-9_]+ is not set", line):
                raise ConfigError(f"{path.name}: option.{name} has a kernel line that is not a configuration line: {line!r}")
        options[name] = effects
    return options


def add_modules(modules: dict[str, tuple[str, str]], source: str, text: str) -> None:
    """The modules of one Android.bp: name to (file, block text)."""
    for block in re.finditer(r"^[A-Za-z_]+\s*\{.*?^\}", text, re.MULTILINE | re.DOTALL):
        if match := re.search(r'^\s+name:\s*"([^"]+)"', block.group(0), re.MULTILINE):
            modules[match.group(1)] = (source, block.group(0))


def module_blocks(overlay: Path) -> dict[str, tuple[str, str]]:
    """Every module of the overlay's Android.bp files."""
    modules: dict[str, tuple[str, str]] = {}
    for bp in sorted(overlay.rglob("Android.bp")):
        add_modules(modules, str(bp.relative_to(overlay.parent)), bp.read_text(encoding="utf-8"))
    return modules


def git(repository: Path, *arguments: str) -> str:
    result = subprocess.run(["git", "-C", str(repository), *arguments], capture_output=True, text=True)
    if result.returncode != 0:
        raise ConfigError(f"git {' '.join(arguments)} in {repository}: {result.stderr.strip()}")
    return result.stdout


def read_pins(path: Path) -> dict[str, str]:
    """pin/repositories.toml: each repository's commit, which the build copies in."""
    if not path.exists():
        return {}
    with path.open("rb") as stream:
        document = tomllib.load(stream)
    pins: dict[str, str] = {}
    for name, table in document.items():
        commit = table.get("commit", "") if isinstance(table, dict) else ""
        if not re.fullmatch(r"[0-9a-f]{40}", commit):
            raise ConfigError(f"{path.name}: {name} has no full commit hash")
        pins[name] = commit
    return pins


def repository_modules(modules: dict[str, tuple[str, str]], repository: Path, commit: str) -> None:
    """Adds the modules of every Android.bp the repository has at the commit."""
    for path in git(repository, "ls-tree", "-r", "--name-only", commit).splitlines():
        if path == "Android.bp" or path.endswith("/Android.bp"):
            add_modules(modules, f"{repository.name}/{path}", git(repository, "show", f"{commit}:{path}"))


def check_effects(on: list[str], options: dict[str, Effects], overlay: Path,
                  pins: dict[str, str] | None = None, repositories: Path | None = None) -> None:
    modules = module_blocks(overlay)
    pins = pins or {}
    seen: dict[str, str] = {}
    for name in on:
        effects = options.get(name)
        if effects is None:
            continue
        for directory in effects.overlay:
            if not (overlay / directory).is_dir():
                raise ConfigError(f"{name} needs overlay/{directory}, which does not exist")
        for repository in effects.repositories:
            if repository not in pins:
                raise ConfigError(f"{name} needs the repository {repository}, which pin/repositories.toml does not pin")
            if repositories is None or not (repositories / repository / ".git").exists():
                raise ConfigError(f"{name} needs the repository {repository} beside this one")
            git(repositories / repository, "cat-file", "-e", f"{pins[repository]}^{{commit}}")
            repository_modules(modules, repositories / repository, pins[repository])
        for module in effects.priv_apps + effects.apps + effects.packages:
            if module in seen:
                raise ConfigError(f"{module} comes from both {seen[module]} and {name}")
            seen[module] = name
        for module, privileged in [(m, True) for m in effects.priv_apps] + [(m, False) for m in effects.apps]:
            if module not in modules:
                raise ConfigError(f"{name} preloads {module}, which no Android.bp under overlay/ defines")
            source, block = modules[module]
            if bool(re.search(r"^\s+privileged:\s*true", block, re.MULTILINE)) != privileged:
                kind = "privileged" if privileged else "ordinary"
                raise ConfigError(f"{name} preloads {module} as {kind}, which {source} does not declare")


def overlay_excludes(on: list[str], options: dict[str, Effects]) -> list[str]:
    wanted = {directory for name in on for directory in options.get(name, Effects([], [], [], [], [])).overlay}
    return sorted({d for name, effects in options.items() if name not in on for d in effects.overlay} - wanted)


def chosen_repositories(on: list[str], options: dict[str, Effects], pins: dict[str, str]) -> list[tuple[str, str]]:
    names = sorted({r for name in on if name in options for r in options[name].repositories})
    return [(name, pins[name]) for name in names]


def kernel_lines(on: list[str], options: dict[str, Effects]) -> list[str]:
    return [line for name in on if name in options for line in options[name].kernel]


def check_kernel(on: list[str], options: dict[str, Effects], kernel_config: Path) -> None:
    """The kernel has the chosen options' lines, and none of the other options' symbols set to y."""
    values: dict[str, str] = {}
    for line in kernel_config.read_text(encoding="utf-8").splitlines():
        if match := re.fullmatch(r"(CONFIG_[A-Z0-9_]+)=(.*)", line):
            values[match.group(1)] = match.group(2)
    for line in kernel_lines(on, options):
        if match := re.fullmatch(r"# (CONFIG_[A-Z0-9_]+) is not set", line):
            if values.get(match.group(1), "n") not in ("n",):
                raise ConfigError(f"the kernel sets {match.group(1)}={values[match.group(1)]}; the configuration needs it off")
        else:
            symbol, value = line.split("=", 1)
            if values.get(symbol) != value:
                raise ConfigError(f"the kernel lacks {line} (it has {values.get(symbol, 'nothing')}): "
                                  "build it with tools/idroid-config.py kernel-fragment")
    needed = {line.split("=", 1)[0] for line in kernel_lines(on, options) if not line.startswith("#")}
    for name, effects in options.items():
        if name in on:
            continue
        for line in effects.kernel:
            symbol = line.split("=", 1)[0]
            if line.endswith("=y") and symbol not in needed and values.get(symbol) in ("y", "m"):
                raise ConfigError(f"the kernel sets {symbol}, which belongs to {name}, an option not chosen")


def options_makefile(on: list[str], options: dict[str, Effects], source: str) -> str:
    preloads = [m for name in on if name in options for m in options[name].priv_apps + options[name].apps]
    packages = preloads + [m for name in on if name in options for m in options[name].packages]

    def listing(variable: str, items: list[str]) -> str:
        return f"{variable} +=" + "".join(f" \\\n    {item}" for item in items) + "\n" if items else ""

    return (
        f"# Generated by tools/idroid-config.py from {source}: do not edit.\n"
        f"# Chosen: {' '.join(on) or 'nothing'}\n\n"
        + listing("PRODUCT_PACKAGES", packages)
        + "\n# Preloaded applications are compiled ahead of time in full: the guest\n"
        "# runs without a JIT.\n"
        + listing("PRODUCT_DEXPREOPT_SPEED_APPS", preloads)
        + "\n# The configuration the image was built with, for reports.\n"
        "PRODUCT_COPY_FILES += \\\n"
        "    vendor/idroid/config/build-config.txt:$(TARGET_COPY_OUT_PRODUCT)/etc/idroid/build-config.txt\n"
    )


def load(args: argparse.Namespace) -> tuple[Menu, list[str], dict[str, Effects], dict[str, str]]:
    menu = read_kconfig(args.kconfig)
    on = chosen(menu, read_config(args.config))
    options = read_options(args.options, menu)
    pins = read_pins(args.pins)
    check_effects(on, options, args.overlay, pins, args.repositories)
    return menu, on, options, pins


def pin(path: Path, name: str, repository: Path) -> str:
    """Records repository NAME's HEAD in the pin file, keeping the other entries."""
    commit = git(repository, "rev-parse", "HEAD").strip()
    if git(repository, "status", "--porcelain").strip():
        raise ConfigError(f"{repository} has uncommitted changes: commit them first")
    pins = read_pins(path)
    pins[name] = commit
    text = ("# The commit of each repository beside this one that an option copies into\n"
            "# the build (config/options.toml, repositories). tools/idroid-config.py pin\n"
            "# NAME records a repository's HEAD.\n")
    for key in sorted(pins):
        text += f'\n[{key}]\ncommit = "{pins[key]}"\n'
    path.write_text(text, encoding="utf-8")
    return commit


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--kconfig", type=Path, default=REPO_ROOT / "Kconfig")
    parser.add_argument("--config", type=Path, default=REPO_ROOT / "config/idroid.config")
    parser.add_argument("--options", type=Path, default=REPO_ROOT / "config/options.toml")
    parser.add_argument("--overlay", type=Path, default=REPO_ROOT / "overlay")
    parser.add_argument("--pins", type=Path, default=REPO_ROOT / "pin/repositories.toml")
    parser.add_argument("--repositories", type=Path, default=REPO_ROOT.parent,
                        help="the directory holding the repositories options copy in (default: beside this one)")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("check")
    commands.add_parser("overlay-excludes")
    commands.add_parser("repositories")
    pinning = commands.add_parser("pin")
    pinning.add_argument("name")
    commands.add_parser("kernel-fragment")
    generate = commands.add_parser("generate")
    generate.add_argument("--aosp-source", type=Path, required=True)
    generate.add_argument("--kernel-artifact", type=Path)
    args = parser.parse_args(argv)
    try:
        if args.command == "pin":
            commit = pin(args.pins, args.name, args.repositories / args.name)
            print(f"pinned {args.name} at {commit}")
            return 0
        menu, on, options, pins = load(args)
        if args.command == "check":
            print("chosen: " + (" ".join(on) or "nothing"))
        elif args.command == "overlay-excludes":
            print("\n".join(overlay_excludes(on, options)))
        elif args.command == "repositories":
            print("\n".join(f"{name} {commit}" for name, commit in chosen_repositories(on, options, pins)))
        elif args.command == "kernel-fragment":
            print("\n".join(kernel_lines(on, options)))
        elif args.command == "generate":
            if args.kernel_artifact is not None:
                check_kernel(on, options, args.kernel_artifact / "kernel/config")
            elif kernel_lines(on, options):
                raise ConfigError("the chosen options change the kernel: pass --kernel-artifact to check it")
            target = args.aosp_source / "vendor/idroid/config"
            target.mkdir(parents=True, exist_ok=True)
            (target / "options.mk").write_text(options_makefile(on, options, "config/idroid.config"), encoding="utf-8")
            (target / "build-config.txt").write_text(args.config.read_text(encoding="utf-8"), encoding="utf-8")
            print("idroid-config: " + (" ".join(on) or "nothing chosen"))
    except (ConfigError, OSError, tomllib.TOMLDecodeError) as error:
        print(f"idroid-config: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
