package com.lunacompanion.cloud;

import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;

@ConfigGroup("lunacloudcohost")
public interface LunaCloudConfig extends Config
{
    @ConfigItem(
        keyName = "endpoint",
        name = "Cloud event endpoint",
        description = "HTTPS URL ending in /events/loot; also used for target signals",
        warning = "This feature submits your IP address to a 3rd-party server not controlled or verified by RuneLite developers"
    )
    default String endpoint()
    {
        return "";
    }

    @ConfigItem(
        keyName = "sharedSecret",
        name = "Cloud event secret",
        description = "RUNE_LITE_SHARED_SECRET configured in the cloud Worker",
        secret = true
    )
    default String sharedSecret()
    {
        return "";
    }
}
