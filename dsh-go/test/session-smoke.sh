#!/bin/sh
# No + menu entry. "cancel" creates a separate mic test with a stalled worker.
set -eu
S="$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"
if [ "${1:-}" = cancel ]; then
    dir=$(sh "$S" new session-cancel 取消自检 session microphone)
else
    dir=$(sh "$S" new session-check 会话自检 session)
fi
cd "$dir"
sh "$S" build
sh "$S" check
cat >backend.c <<'C'
#include "phonehw_plugin.h"
#include <string.h>
#include <unistd.h>
int phonehw_session(const PhoneHost *host, const char *event, const char *input,
                    const int16_t *pcm, unsigned frames, char *output, unsigned capacity) {
    (void)host; (void)pcm; (void)frames; (void)capacity;
    static int slow;
    output[0] = 0;
    if (!strcmp(event, "event")) {
        if (!strcmp(input, "exit")) _exit(11);
        if (!strcmp(input, "stall")) sleep(5);
        if (!strcmp(input, "slow")) slow = 1;
    }
    if (slow && !strcmp(event, "pcm")) usleep(170000);
    return 0;
}
C
cat >index.html <<'HTML'
<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
<link rel="stylesheet" href="style.css">
<button>mic</button><button>slow</button><button>exit</button><button>stall</button>
<button>normal</button><button>stop</button><pre></pre><script src="ui.js"></script>
HTML
echo 'button{width:100%;height:10vh}pre{white-space:pre-wrap}' >style.css
cat >ui.js <<'JS'
const display = msg => document.querySelector('pre').textContent = JSON.stringify(msg,null,2)
window.onPhoneHWSession = display
for (const button of document.querySelectorAll('button')) button.onclick = () => {
  const mode = button.textContent
  const ack = JSON.parse(mode === 'stop' ? PhoneHW.session('stop','') :
    PhoneHW.session('start',mode === 'mic' ? 'mic' : 'tone'))
  display(ack)
  if (ack.accepted && mode === 'mic' && document.body.hasAttribute('data-block'))
    PhoneHW.session('event','stall')
  if (ack.accepted && ['slow','exit','stall'].includes(mode)) PhoneHW.session('event',mode)
}
PhoneHW.ready()
JS
if [ "${1:-}" = cancel ]; then
    sed -i 's/<button>mic/<body data-block><button>mic/' index.html
fi
sh "$S" build
sh "$S" publish
