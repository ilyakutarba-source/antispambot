"""Read-only MTProto bridge. Stdout contains a single JSON response."""
import asyncio
import json
import logging
import os
import stat
import sys
from pathlib import Path

try:
    from telethon import TelegramClient, errors, functions, types, utils
except ImportError:
    print('{"status":"UNAVAILABLE","detail":"telethon_not_installed"}')
    sys.exit(0)

logging.disable(logging.CRITICAL)


async def scan(chat_id, reference, scan_limit, target=None):
    os.umask(0o077)
    folder = Path(os.environ["MTPROTO_SESSION_DIR"])
    folder.mkdir(parents=True, exist_ok=True, mode=0o700)
    if not folder.is_dir() or (os.name == "posix" and stat.S_IMODE(folder.stat().st_mode) & 0o077):
        return {"status": "UNAVAILABLE", "detail": "session_directory_permissions"}
    session = folder / "moderator.session"
    if session.is_symlink() or (session.exists() and os.name == "posix"
                                and stat.S_IMODE(session.stat().st_mode) & 0o077):
        return {"status": "UNAVAILABLE", "detail": "session_file_permissions"}
    token = os.environ["TELEGRAM_TOKEN"]
    client = TelegramClient(str(session), int(os.environ["MTPROTO_API_ID"]),
                            os.environ["MTPROTO_API_HASH"], receive_updates=False,
                            timeout=8, request_retries=0, connection_retries=0, auto_reconnect=False,
                            flood_sleep_threshold=0, raise_last_call_error=True)
    try:
        client.session.save_entities = False
        await client.start(bot_token=token)
        me = await client.get_me()
        if not me or not me.bot or me.id != int(token.split(":", maxsplit=1)[0]):
            return {"status": "UNAVAILABLE", "detail": "session_identity_mismatch"}
        channel = await resolve_supergroup(client, chat_id, reference)
        if channel is None:
            return {"status": "UNAVAILABLE", "detail": "supergroup_not_resolved"}
        total, seen, candidates, detail = await enumerate_members(client, channel, scan_limit, target=target)
        checked = await confirm_deleted(client, channel, candidates)
        return {"status": "OK", "observed": len(seen), "total": total,
                "detail": detail, "candidates": checked}
    finally:
        await client.disconnect()


async def resolve_supergroup(client, chat_id, reference):
    if reference == str(chat_id):
        channel_id, peer_type = utils.resolve_id(chat_id)
        if peer_type is not types.PeerChannel:
            return None
        # Telegram documents zero access hash for bots that have no cached full hash.
        response = await client(functions.channels.GetChannelsRequest(
            [types.InputChannel(channel_id, 0)]))
        channel = next((chat for chat in response.chats
                        if isinstance(chat, types.Channel) and chat.id == channel_id), None)
    else:
        channel = await client.get_entity(reference)

    if (not isinstance(channel, types.Channel) or not channel.megagroup
            or utils.get_peer_id(channel) != chat_id):
        return None
    access_hash = channel.access_hash if not channel.min else None
    return types.InputChannel(channel.id, access_hash or 0)


def current_member_id(member):
    if isinstance(member, types.ChannelParticipantBanned):
        if not member.left and isinstance(member.peer, types.PeerUser):
            return member.peer.user_id
        return None
    return getattr(member, "user_id", None)


async def enumerate_members(client, channel, scan_limit, *, target=None):
    seen = set()
    candidates = {}
    total = None
    detail = "api_page_exhausted"
    offset = 0
    while offset < scan_limit:
        requested = min(100, scan_limit - offset)
        page = await participants_page(client, channel, offset, requested)
        if not isinstance(page, types.channels.ChannelParticipants):
            return total, seen, candidates, "unexpected_participant_page"
        total = page.count if total is None else max(total, page.count)
        by_id = {user.id: user for user in page.users if isinstance(user, types.User)}
        member_ids = [user_id for member in page.participants
                      if (user_id := current_member_id(member)) is not None]
        previous = len(seen)
        for user_id in member_ids:
            if user_id in seen:
                continue
            seen.add(user_id)
            user = by_id.get(user_id)
            if user and user.deleted is True and (target is None or user_id == target):
                candidates[user_id] = (user, offset, requested)
            if target == user_id:
                return total, seen, candidates, "target_seen"
        offset += len(page.participants)
        if not page.participants:
            break
        if member_ids and len(seen) == previous:
            detail = "no_pagination_progress"
            break
    else:
        detail = "scan_limit"
    return total, seen, candidates, detail


async def participants_page(client, channel, offset, limit):
    return await client(functions.channels.GetParticipantsRequest(
        channel, types.ChannelParticipantsRecent(), offset, limit, 0))


async def confirm_deleted(client, channel, candidates):
    confirmed = {}
    valid = [user for user, _, _ in candidates.values() if not user.min and user.access_hash is not None]
    for offset in range(0, len(valid), 50):
        batch = valid[offset:offset + 50]
        try:
            response = await client(functions.users.GetUsersRequest(
                [types.InputUser(user.id, user.access_hash) for user in batch]))
            refreshed = {user.id: user for user in response if isinstance(user, types.User) and not user.min}
        except errors.FloodError:
            raise
        except errors.RPCError:
            # Do not penalize a user based on a failed confirmation.
            refreshed = {}
        for user in batch:
            fresh = refreshed.get(user.id)
            if fresh is not None:
                confirmed[user.id] = "DELETED" if fresh.deleted is True else "ACTIVE"

    # Deleted users can lack an access hash. Re-read their page with hash=0 and require explicit membership.
    pages = {}
    for user_id, (_, offset, limit) in candidates.items():
        if user_id in confirmed:
            continue
        key = (offset, limit)
        if key not in pages:
            pages[key] = await check_page(client, channel, offset, limit)
        confirmed[user_id] = pages[key].get(user_id, "UNKNOWN")
    return [{"id": user_id, "status": status} for user_id, status in sorted(confirmed.items())]


async def check_page(client, channel, offset, limit):
    try:
        page = await participants_page(client, channel, offset, limit)
    except errors.FloodError:
        raise
    except errors.RPCError:
        return {}
    if not isinstance(page, types.channels.ChannelParticipants):
        return {}
    members = {current_member_id(member) for member in page.participants}
    return {user.id: "DELETED" if user.deleted is True else "ACTIVE"
            for user in page.users if isinstance(user, types.User) and user.id in members
            and (not user.min or user.deleted is True)}


if __name__ == "__main__":
    try:
        target = int(sys.argv[4]) if len(sys.argv) == 5 else None
        outcome = asyncio.run(scan(int(sys.argv[1]), sys.argv[2], int(sys.argv[3]), target))
    except errors.FloodError as exc:
        outcome = {"status": "RATE_LIMITED", "detail": "mtproto_flood_wait",
                   "retry_after": max(60, getattr(exc, "seconds", 60) or 60)}
    except (errors.ChatAdminRequiredError, errors.ChannelPrivateError, errors.ChannelInvalidError):
        outcome = {"status": "UNAVAILABLE", "detail": "participant_access_denied"}
    except (errors.RPCError, OSError, ValueError, KeyError, RuntimeError):
        outcome = {"status": "UNAVAILABLE", "detail": "mtproto_session_or_request_failed"}
    except Exception:
        outcome = {"status": "UNAVAILABLE", "detail": "bridge_failed"}
    print(json.dumps(outcome, separators=(",", ":")))
