# Joining from Bedrock

Ask the owner which sign-in the server uses, what address to enter and which Bedrock port to use. The plugins run on the server. You don’t need to install a mod or a proxy.

| Server setup | Account you need | Whitelist |
| --- | --- | --- |
| Bridge with Identity | Sign in to Xbox in Bedrock. You can play without owning Java Edition. | Give the owner your exact Xbox gamertag, including spaces and capitals. Try joining once when they’re ready, wait for approval and reconnect. |
| Bridge with Java sign-in | Sign in to Xbox in Bedrock, then follow the Microsoft prompt for an account that owns Java Edition. | Ask the owner to whitelist your Java profile. |

Use only the sign-in flow you started on a server you trust. Never send the owner your password, a token or a sign-in code. Switching account types can give you a different inventory.

## Add the server

1. Use a compatible Bedrock client. This preview targets Bedrock 26.71. On Windows and mobile, look for **Play → Servers → Add Server**.
2. Name the entry, enter the domain or IPv4 address and enter the port separately. The default is **19132**. A private address works only on a network that can reach it.
3. Join and accept the server resource pack to see registered custom heads. A new head may need a full server restart and another join before it appears.
4. Type `/geyser bridge` to check your input mode, ping and view distance, or open the available settings. Move an item, disconnect and join again with the same account.

Xbox mode may give you a name starting with a dot. Ordinary chat is labeled for Java players. With Java sign-in, this preview can display chat but cannot send signed player messages. Commands that need Java signatures can fail in both modes.

## Consoles and troubleshooting

Some consoles don’t offer **Add Server**. If you and the host share a LAN and they enabled discovery, look for the game in the LAN list. Discovery is experimental. See [Geyser’s console guide](https://geysermc.org/wiki/geyser/using-geyser-with-consoles/) for platform limits. This preview hasn't been verified on mobile or console hardware.

If joining fails, ask the owner to check the version, Bedrock listener, whitelist, and whether the Bedrock port is reachable over both TCP and UDP. A working Java connection alone doesn't confirm Bedrock is ready. [Host setup](../README.md)
