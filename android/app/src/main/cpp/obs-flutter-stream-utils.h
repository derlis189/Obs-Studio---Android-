// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once

#include <cstdint>
#include <string>

std::string obs_flutter_trim_whitespace(const std::string &raw);
std::string obs_flutter_normalize_stream_server(const std::string &raw);
std::string obs_flutter_infer_platform_from_server(const std::string &server,
                                                   const std::string &savedService);
bool obs_flutter_validate_stream_endpoint(const std::string &server,
                                          const std::string &key,
                                          const std::string &platform,
                                          std::string &errOut);
std::string obs_flutter_describe_stream_stop_code(int64_t code);
