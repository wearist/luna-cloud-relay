# Luna Cloud Co-host

This RuneLite plugin reports the NPC you are fighting and the loot RuneLite
detects to the Luna Cloud Co-host. The cloud service uses those events to open
and resolve Twitch predictions. The cloud service applies the configured
rare-drop rules; NPCs without qualifying rare-drop choices may not get a poll.

## Configuration

In the plugin settings, set:

- **Cloud event endpoint** to the HTTPS Worker URL ending in `/events/loot`.
- **Cloud event secret** to the same value configured as
  `RUNE_LITE_SHARED_SECRET` on the Worker.

The plugin derives the target-event endpoint from the loot endpoint. Keep the
shared secret private and do not commit it to this repository.

## Data sent

When configured, the plugin sends an event ID and NPC name for target updates.
Loot events also include item names and quantities. Requests are sent over
HTTPS. The plugin does not capture or upload game video, screen contents, or
chat messages. As with any HTTPS request, the Worker can also see your IP
address.

The plugin requires the Luna Cloud Worker to be deployed and configured
separately. This source repository does not contain Worker credentials.
