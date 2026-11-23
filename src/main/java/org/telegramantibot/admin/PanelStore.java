package org.telegramantibot.admin;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class PanelStore {
    record Panel(long message, long group, UUID revision, String input) {}
    record Choice(String command, String argument, long group) {}
    record Button(String label, String command, String argument) {
        Button(String label, String command) { this(label, command, ""); }
    }
    record Control(UUID token, Button button) {}
    record Menu(UUID revision, List<List<Control>> rows) {
        Map<String, Object> markup() {
            return Map.of("inline_keyboard", rows.stream().map(row -> row.stream().map(control ->
                    Map.of("text", control.button().label(), "callback_data", "panel:" + control.token())).toList()).toList());
        }
    }

    private final JdbcClient db;

    public PanelStore(JdbcClient db) {
        this.db = db;
    }

    Optional<Panel> last(long owner) {
        return db.sql("select message_id,group_id,revision,input_kind from admin_panel where owner_id=:owner")
                .param("owner", owner).query((rs, row) -> new Panel(rs.getLong(1), rs.getLong(2),
                        rs.getObject(3, UUID.class), rs.getString(4))).optional();
    }

    static Menu menu(List<List<Button>> keys) {
        return new Menu(UUID.randomUUID(), keys.stream().map(row -> row.stream()
                .map(button -> new Control(UUID.randomUUID(), button)).toList()).toList());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void activate(long owner, long message, long group, String input, Menu menu) {
        UUID session = UUID.randomUUID();
        db.sql("""
                insert into admin_panel (owner_id,message_id,group_id,session_id,revision,input_kind,created_at,expires_at)
                values (:owner,:msg,:group,:session,:rev,:input,now(),now() + interval '15 minutes')
                on conflict (owner_id) do update set message_id=excluded.message_id, group_id=excluded.group_id,
                    session_id=excluded.session_id,revision=excluded.revision,input_kind=excluded.input_kind,
                    created_at=excluded.created_at,expires_at=excluded.expires_at
                """).param("owner", owner).param("msg", message).param("group", group).param("session", session).param("rev", menu.revision())
                .param("input", input).update();
        replaceButtons(owner, session, menu);
    }

    @Transactional
    public Map<String, Object> publish(long owner, long message, long group, String input, List<List<Button>> keys) {
        Menu menu = menu(keys);
        UUID session = db.sql("""
                update admin_panel set group_id=:group,revision=:rev,input_kind=:input,expires_at=now()+interval '15 minutes'
                where owner_id=:owner and message_id=:msg and message_id>0 returning session_id
                """).param("owner", owner).param("msg", message).param("group", group).param("rev", menu.revision())
                .param("input", input).query(UUID.class).single();
        replaceButtons(owner, session, menu);
        return menu.markup();
    }

    private void replaceButtons(long owner, UUID session, Menu menu) {
        db.sql("delete from admin_button where owner_id=:owner").param("owner", owner).update();
        menu.rows().stream().flatMap(List::stream).forEach(control -> {
            Button button = control.button();
            db.sql("""
                    insert into admin_button (token,owner_id,session_id,revision,command,argument,expires_at)
                    values (:token,:owner,:session,:rev,:command,:arg,
                      now() + case when :command like 'confirm_%' then interval '2 minutes' else interval '15 minutes' end)
                    """).param("token", control.token()).param("owner", owner).param("session", session).param("rev", menu.revision())
                    .param("command", button.command()).param("arg", button.argument()).update();
        });
    }

    Optional<Choice> claim(long owner, long message, UUID token) {
        return db.sql("""
                delete from admin_button b using admin_panel p
                where b.token=:token and p.owner_id=:owner and p.message_id=:msg and p.message_id>0
                  and b.owner_id=p.owner_id and b.session_id=p.session_id and b.revision=p.revision
                  and b.expires_at>now() and p.expires_at>now()
                returning b.command,b.argument,p.group_id
                """).param("token", token).param("owner", owner).param("msg", message)
                .query((rs, row) -> new Choice(rs.getString(1), rs.getString(2), rs.getLong(3))).optional();
    }

    Optional<Panel> consumeInput(long owner, UUID revision) {
        return db.sql("""
                with old as (select message_id,group_id,revision,input_kind from admin_panel
                  where owner_id=:owner and revision=:rev and input_kind is not null and expires_at>now() for update)
                update admin_panel p set input_kind=null from old where p.owner_id=:owner
                returning old.message_id,old.group_id,old.revision,old.input_kind
                """).param("owner", owner).param("rev", revision).query((rs, row) -> new Panel(rs.getLong(1), rs.getLong(2),
                        rs.getObject(3, UUID.class), rs.getString(4))).optional();
    }
}
