# Program och bibliotek från andra

Filerna i `app/src/main/jniLibs` är oförändrade byggen från [Termux paketarkiv](https://packages.termux.dev/apt/termux-main/).
De har bara fått nya filnamn, eftersom Android kräver att de heter `lib….so`.

| Fil i appen | Ursprung | Version | Licens | Källkod |
|---|---|---|---|---|
| `libproot.so`, `libproot-loader.so` | PRoot | 5.1.107.105 | [GPL 2.0](proot-GPL-2.0.txt) | [termux/proot](https://github.com/termux/proot) och [byggreceptet](https://github.com/termux/termux-packages/tree/master/packages/proot) |
| `libtalloc.so` | talloc | 2.6.0 | [LGPL 3.0](talloc-LGPL-3.0.txt) | [talloc.samba.org](https://talloc.samba.org/) och [byggreceptet](https://github.com/termux/termux-packages/tree/master/packages/libtalloc) |
| `libandroid-shmem.so` | libandroid-shmem | 0.7 | [BSD 3-Clause](libandroid-shmem-BSD-3-Clause.txt) | [termux/libandroid-shmem](https://github.com/termux/libandroid-shmem) |

PRoot körs som ett eget program, skilt från appen. `tools/hamta-proot.py` hämtar filerna på nytt och visar deras kontrollsummor.

Typsnittet Familjen Grotesk har [OFL](FamiljenGrotesk-OFL.txt) och ikonerna, Material Symbols, har [Apache 2.0](MaterialSymbols-Apache-2.0.txt).

Docker är ett varumärke som tillhör Docker, Inc. Appen har ingen koppling till företaget.
