// Docker answers with the environment and the command line of every container, and the passwords are in there.
// Only what Alloy and stack-watch use goes on.

async function ask(r, view) {
    const answer = await r.subrequest('/docker' + r.uri, { args: r.variables.args || '' });
    if (answer.status !== 200) {
        r.return(answer.status);
        return;
    }
    r.headersOut['Content-Type'] = 'application/json';
    r.return(200, JSON.stringify(view(JSON.parse(answer.responseText))));
}

function list(r) {
    return ask(r, (containers) => containers.map((c) => ({
        Id: c.Id,
        Names: c.Names,
        Image: c.Image,
        State: c.State,
        Status: c.Status,
        Ports: c.Ports,
        HostConfig: { NetworkMode: (c.HostConfig || {}).NetworkMode },
        NetworkSettings: c.NetworkSettings,
    })));
}

function inspect(r) {
    return ask(r, (c) => ({
        Id: c.Id,
        Name: c.Name,
        State: {
            Status: c.State.Status,
            Running: c.State.Running,
            Restarting: c.State.Restarting,
            StartedAt: c.State.StartedAt,
            FinishedAt: c.State.FinishedAt,
        },
        Config: { Tty: c.Config.Tty },
    }));
}

export default { list, inspect };
