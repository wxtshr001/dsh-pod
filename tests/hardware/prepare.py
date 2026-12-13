"""Build a second test kernel using the example's Vulkan setup and readback."""
from pathlib import Path
import struct

out = Path('build/hwdiag')
words = struct.iter_unpack('<I', (out / 'yuv.spv').read_bytes())
(out / 'shader_spv.h').write_text('static const uint32_t gpu_shader_spv[] = {' +
                                  ','.join(hex(w) for w, in words) + '};\n')
source = Path('plugins/examples/gpu/plugin.c').read_text(encoding='utf-8')
for old, new in [
    ('memset(mapped, 0, (size_t)BUFFER_SIZE);', '''
    uint32_t reference[VALUE_COUNT];
    if (!input || strlen(input) != 12 * VALUE_COUNT) goto cleanup;
    for (unsigned i = 0; i < VALUE_COUNT; i++) {
        if (sscanf(input + i*12, "%6x%6x", &((uint32_t *)mapped)[i], &reference[i]) != 2)
            goto cleanup;
    }'''),
    ('UINT32_C(0x51a4c0de) ^ i', 'reference[i]'),
]:
    if source.count(old) != 1:
        raise ValueError('GPU example changed: ' + old)
    source = source.replace(old, new)
(out / 'yuv.c').write_text(source, encoding='utf-8')
