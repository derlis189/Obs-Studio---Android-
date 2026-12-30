// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once

#include <obs.h>

namespace obs_android_native_i18n {

inline int active_lang_index()
{
    const char *loc = obs_initialized() ? obs_get_locale() : nullptr;
    if (!loc || !*loc) return 0; // es-ES
    if ((loc[0] == 'p' || loc[0] == 'P') && (loc[1] == 't' || loc[1] == 'T')) return 1; // pt-BR
    if ((loc[0] == 'e' || loc[0] == 'E') && (loc[1] == 'n' || loc[1] == 'N')) return 2; // en-US
    return 0;
}

inline const char *pick(const char *es, const char *ptBr, const char *enUs)
{
    switch (active_lang_index()) {
    case 1: return ptBr;
    case 2: return enUs;
    default: return es;
    }
}

} // namespace obs_android_native_i18n

#define NTR(es, pt, en) ::obs_android_native_i18n::pick((es), (pt), (en))
