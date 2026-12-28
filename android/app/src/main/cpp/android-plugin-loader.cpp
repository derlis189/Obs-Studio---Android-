// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-plugin-loader.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif
#include <obs.h>
#ifndef OBS_RUST_CORE
#include <mbedtls/sha256.h>
#endif
#include <dirent.h>
#include <elf.h>
#include <fstream>
#include <set>
#include <vector>
#include <cstring>
#include <sys/stat.h>

namespace {
bool read_binary(const std::string &path, std::vector<unsigned char> &bytes)
{
    std::ifstream input(path, std::ios::binary | std::ios::ate);
    auto length = input.tellg();
    if (length < static_cast<std::streamoff>(sizeof(Elf64_Ehdr)) || length > 256 * 1024 * 1024) return false;
    bytes.resize(size_t(length)); input.seekg(0);
    return bool(input.read(reinterpret_cast<char *>(bytes.data()), bytes.size()));
}
#ifndef OBS_RUST_CORE
bool dependencies(const std::vector<unsigned char> &bytes, std::vector<std::string> &names)
{
    Elf64_Ehdr header; memcpy(&header, bytes.data(), sizeof(header));
    if (memcmp(header.e_ident, ELFMAG, SELFMAG) || header.e_ident[EI_CLASS] != ELFCLASS64 ||
        header.e_machine != EM_AARCH64 || header.e_type != ET_DYN || header.e_phentsize != sizeof(Elf64_Phdr) ||
        header.e_phoff > bytes.size() || header.e_phnum > (bytes.size() - header.e_phoff) / sizeof(Elf64_Phdr)) return false;
    std::vector<Elf64_Phdr> segments(header.e_phnum);
    memcpy(segments.data(), bytes.data() + header.e_phoff, segments.size() * sizeof(Elf64_Phdr));
    uint64_t stringAddress = 0, stringSize = 0;
    std::vector<uint64_t> needed;
    for (auto segment : segments) {
        if (segment.p_type == PT_LOAD && (segment.p_flags & (PF_W | PF_X)) == (PF_W | PF_X)) return false;
        if (segment.p_type != PT_DYNAMIC) continue;
        if (segment.p_offset > bytes.size() || segment.p_filesz > bytes.size() - segment.p_offset) return false;
        for (size_t offset = 0; offset + sizeof(Elf64_Dyn) <= segment.p_filesz; offset += sizeof(Elf64_Dyn)) {
            Elf64_Dyn entry; memcpy(&entry, bytes.data() + segment.p_offset + offset, sizeof(entry));
            if (entry.d_tag == DT_NULL) break;
            if (entry.d_tag == DT_STRTAB) stringAddress = entry.d_un.d_ptr;
            if (entry.d_tag == DT_STRSZ) stringSize = entry.d_un.d_val;
            if (entry.d_tag == DT_NEEDED) needed.push_back(entry.d_un.d_val);
        }
    }
    if (needed.empty()) return true;
    for (auto segment : segments) {
        if (segment.p_type != PT_LOAD || stringAddress < segment.p_vaddr || stringAddress - segment.p_vaddr >= segment.p_filesz) continue;
        auto delta = stringAddress - segment.p_vaddr;
        if (segment.p_offset > bytes.size() || delta > bytes.size() - segment.p_offset) return false;
        auto offset = segment.p_offset + delta;
        if (stringSize > bytes.size() - offset) return false;
        for (auto index : needed) {
            if (index >= stringSize) return false;
            auto *name = reinterpret_cast<const char *>(bytes.data() + offset + index);
            auto *end = static_cast<const char *>(memchr(name, 0, stringSize - index));
            if (!end || name == end) return false;
            names.emplace_back(name, end);
        }
        return true;
    }
    return false;
}
#endif
bool mobile_dependencies(const std::string &path, const std::string &libraries, std::set<std::string> &visited)
{
    if (!visited.insert(path).second) return true;
    std::vector<unsigned char> bytes;
#ifdef OBS_RUST_CORE
    if (!read_binary(path, bytes)) return false;
    ObsRustElfDep deps[64]{};
    const ObsRustElfResult r = obs_rust_elf64_inspect(bytes.data(), bytes.size(), deps, 64);
    if (!r.valid) return false;
    const uint32_t count = r.dep_count < 64u ? r.dep_count : 64u;
    for (uint32_t i = 0; i < count; ++i) {
        if (size_t(deps[i].off) + size_t(deps[i].len) > bytes.size()) return false;
        std::string name(reinterpret_cast<const char *>(bytes.data() + deps[i].off), deps[i].len);
        const auto dependency = libraries + "/" + name;
        struct stat info{};
        if (stat(dependency.c_str(), &info) == 0 && !mobile_dependencies(dependency, libraries, visited)) return false;
    }
    return true;
#else
    std::vector<std::string> names;
    if (!read_binary(path, bytes) || !dependencies(bytes, names)) return false;
    for (auto &name : names) {
        if (name.find('/') != std::string::npos || name.find("libQt") == 0 || name == "libobs-studio.so") return false;
        const auto dependency = libraries + "/" + name;
        struct stat info{};
        if (stat(dependency.c_str(), &info) == 0 && !mobile_dependencies(dependency, libraries, visited)) return false;
    }
    return true;
#endif
}
bool verified(const std::string &binary, const std::string &directory)
{
    obs_data_t *manifest = obs_data_create_from_json_file((directory + "/.integrity.json").c_str());
    if (!manifest) return false;
    std::string expected = obs_data_get_string(manifest, "sha256"); obs_data_release(manifest);
    if (expected.size() != 64) return false;
    std::ifstream input(binary, std::ios::binary);
    if (!input) return false;
    char buffer[65536];
#ifdef OBS_RUST_CORE
    ObsRustSha256Ctx digest{};
    obs_rust_sha256_init(&digest);
    while (input) {
        input.read(buffer, sizeof(buffer));
        if (input.gcount() > 0) {
            obs_rust_sha256_update(&digest, reinterpret_cast<const uint8_t *>(buffer), size_t(input.gcount()));
        }
    }
    if (!input.eof()) return false;
    uint8_t actual[65]{};
    if (!obs_rust_sha256_final_hex(&digest, actual, sizeof(actual))) return false;
    return obs_rust_const_time_eq(
        actual, 64, reinterpret_cast<const uint8_t *>(expected.data()), expected.size());
#else
    unsigned char hash[32];
    mbedtls_sha256_context digest; mbedtls_sha256_init(&digest);
    bool ok = mbedtls_sha256_starts(&digest, 0) == 0;
    while (ok && input) { input.read(buffer, sizeof(buffer));
        if (input.gcount() > 0) ok = mbedtls_sha256_update(&digest, reinterpret_cast<const unsigned char *>(buffer), size_t(input.gcount())) == 0;
    }
    ok = ok && input.eof() && mbedtls_sha256_finish(&digest, hash) == 0;
    mbedtls_sha256_free(&digest);
    if (!ok) return false;
    char actual[65];
    for (size_t i = 0; i < 32; ++i) snprintf(actual + i * 2, 3, "%02x", hash[i]);
    return expected == actual;
#endif
}
void load(const std::string &binary, const std::string &data, const std::string &libraries)
{
    std::set<std::string> visited;
    if (!mobile_dependencies(binary, libraries, visited)) {
        blog(LOG_WARNING, "[mobile-plugin] Requires a headless Android build or has invalid ELF: %s", binary.c_str()); return;
    }
    obs_module_t *module = nullptr;
    if (obs_open_module(&module, binary.c_str(), data.c_str()) == MODULE_SUCCESS && module && obs_init_module(module))
        blog(LOG_INFO, "[mobile-plugin] Loaded %s", binary.c_str());
}
}
void android_load_mobile_plugins(const std::string &libraries, const std::string &files)
{
    for (const char *name : {"obs-advanced-masks", "obs-stroke-glow-shadow", "obs-composite-blur", "waveform", "html-source"}) {
        const std::string soname = std::string("lib") + name + ".so";
        const std::string data = files + "/obs-modules/core/" + name;
        std::string binary = libraries + "/" + soname;
        struct stat info{};
        if (stat(binary.c_str(), &info) == 0) {
            load(binary, data, libraries);
        } else {
            // Bundled APK plugins when jniLibs.useLegacyPackaging=false (signed by APK, loaded via linker namespace).
            obs_module_t *module = nullptr;
            if (obs_open_module(&module, soname.c_str(), data.c_str()) == MODULE_SUCCESS && module && obs_init_module(module)) {
                blog(LOG_INFO, "[mobile-plugin] Loaded bundled %s", soname.c_str());
            }
        }
    }
    const std::string root = files + "/obs-studio/plugins";
    DIR *directory = opendir(root.c_str());
    if (!directory) return;
    while (auto *entry = readdir(directory)) {
        std::string name = entry->d_name;
        if (name.empty() || name[0] == '.') continue;
        std::string path = root + "/" + name;
        std::string binary = path + "/lib" + name + ".so";
        if (verified(binary, path)) load(binary, path + "/data", libraries);
        else blog(LOG_WARNING, "[mobile-plugin] Missing or mismatched SHA-256; reinstall %s", name.c_str());
    }
    closedir(directory);
}
