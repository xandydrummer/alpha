import sqlite3
from flask import Flask, request, session, render_template_string, redirect, url_for
from werkzeug.security import generate_password_hash, check_password_hash
import datetime

app = Flask(__name__)
app.secret_key = 'chave_secreta_rh_brl_2023' # Em produção, use uma chave aleatória

# --- BANCO DE DADOS (SQLite) ---
def init_db():
    with sqlite3.connect('rh_database.db') as conn:
        cursor = conn.cursor()
        # Tabela de Usuários do Sistema (Admin, Gerente, Funcionário)
        cursor.execute('''
            CREATE TABLE IF NOT EXISTS usuarios (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                username TEXT UNIQUE NOT NULL,
                password TEXT NOT NULL,
                role TEXT NOT NULL -- 'admin', 'gerente', 'usuario'
            )
        ''')
        # Tabela de Funcionários da Empresa
        cursor.execute('''
            CREATE TABLE IF NOT EXISTS funcionarios (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                nome TEXT NOT NULL,
                cpf TEXT UNIQUE NOT NULL,
                cargo TEXT NOT NULL,
                salario_base REAL NOT NULL,
            )
        ''')
        # Criar um admin padrão se não existir (usuário: admin | senha: admin123)
        cursor.execute("INSERT OR IGNORE INTO usuarios (username, password, role) VALUES ('admin', 'admin123', 'admin')")
        conn.commit()

init_db()

# --- LÓGICA DE CÁLCULO TRABALHISTA (CLT) ---
def calcular_pagamento(salario_base):
    """
    Simulação de cálculos básicos da legislação brasileira:
    1. FGTS = 8% do salário bruto.
    2. INSS = Tabela progressiva simplificada (exemplo).
    3. Salário Líquido = Bruto - Descontos.
    """
    fgts = salario_base * 0.08
    
    # Simulação de faixas de INSS (Tabelas variam anualmente, aqui usamos uma lógica fixa simplificada)
    if salario_base <= 1412:
        inss = salario_base * 0.075
    elif salario_base <= 2666:
        inss = (salario_base * 0.09) - 7.5
    else:
        inss = (salario_base * 0.12) - 120.0

    salario_liquido = salario_base - inss
    return {
        "bruto": salario_base,
        "fgts": fgts,
        "inss": inss,
        "liquido": salario_liquido
    }

# --- TEMPLATES (HTML integrado) ---
LAYOUT = """
<!DOCTYPE html>
<html lang="pt-br">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>RH Brasil - Sistema de Gestão</title>
    <link href="https://cdn.jsdelivr.net/npm/bootstrap@5.3.0/dist/css/bootstrap.min.css" rel="stylesheet">
    <style>
        body { background-color: #f8f9fa; }
        .navbar { margin-bottom: 20px; }
        .card { border-radius: 15px; box-shadow: 0 4px 6px rgba(0,0,0,0.1); }
    </style>
</head>
<body>
<nav class="navbar navbar-expand-lg navbar-dark bg-primary">
    <div class="container">
        <a class="navbar-brand" href="/">RH Brasil Sistema</a>
        <div class="navbar-nav ms-auto">
            {% if session.get('user') %}
                <span class="nav-link text-white">Olá, {{ session['username'] }} ({{ session['role']'] }})</span>
                <a class="nav-link text-white" href="/logout">Sair</a>
            {% endif %}
        </div>
    </div>
</nav>
<div class="container">
    {% block content %}{% endblock %}
</div>
</body>
</html>
"""

LOGIN_HTML = """
{% extends "layout" %}
{% block content %}
<div class="row justify-content-center mt-5">
    <div class="col-md-4">
        <div class="card p-4">
            <h2 class="text-center">Acesso ao Sistema</h2>
            <form method="POST" action="/login">
                <div class="mb-3">
                    <label>Usuário</label>
                    <input type="text" name="username" class="form-control" required>
                </div>
                <div class="mb-3">
                    <label>Senha</label>
                    <input type="password" name="password" class="form-control" required>
                </div>
                <button type="submit" class="btn btn-primary w-100">Entrar</button>
            </form>
        </div>
    </div>
</div>
{% endblock %}
"""

DASHBOARD_HTML = """
{% extends "layout" %}
{% block content %}
<h1>Painel de Controle</h1>
<p>Bem-vindo ao módulo de RH. Seu nível de acesso: <strong>{{ session['role'] }}</strong></p>

<div class="row mt-4">
    <div class="col-md-12">
        <div class="card p-4">
            <h3>Lista de Funcionários e Folha de Pagamento</h3>
            <table class="table table-striped mt-3">
                <thead>
                    <tr>
                        <th>ID</th>
                        <th>Nome</th>
                        <th>Cargo</th>
                        <th>Salário Bruto</th>
                        <th>FGTS (8%)</th>
                        <th>INSS</th>
                        <th>Líquido Estimado</th>
                    </tr>
                </thead>
                <tbody>
                    {% for f in funcionarios %}
                    <tr>
                        <td>{{ f[0] }}</td>
                        <td>{{ f[1] }}</td>
                        <td>{{ f[2] }}</td>
                        <td>R$ {{ "%.2f"|format(f[3]) }}</td>
                        <td>R$ {{ "%.2f"|format(calculos[f[0]]['fgts']) }}</td>
                        <td>R$ {{ "%.2f"|format(calculos[f[0]]['inss']) }}</td>
                        <td>R$ {{ "%.2f"|format(calculos[f[0]]['liquido']) }}</td>
                    </tr>
                    {% endfor %}
                </tbody>
            </table>
        </div>
    </div>

    {% if session['role'] == 'admin' %}
    <div class="col-md-12 mt-4">
        <div class="card p-4 border-danger">
            <h3 class="text-danger">Área Restrita (Apenas Admin)</h3>
            <p>Gerenciar cadastros e configurações de impostos legais.</p>
            <form method="POST" action="/adicionar_funcionario">
                <input type="text" name="nome" placeholder="Nome Completo" class="form-control mb-2">
                <input type="text" name="cpf" placeholder="CPF" class="form-control mb-2">
                <input type="text" name="cargo" placeholder="Cargo" class="form-control mb-2">
                <input type="number" name="salario" placeholder="Salário Bruto" class="form-control mb-2">
                <button type="submit" class="btn btn-danger">Cadastrar Funcionário</button>
            </form>
        </div>
    </div>
    {% endif %}
</div>
{% endblock %}
"""

# --- ROTAS DO SISTEMA ---

@app.route('/')
def index():
    if 'user' not in session:
        return render_template_string(LOGIN_HTML)
    return render_template_string(DASHBOARD_HTML)

@app.route('/login', methods=['GET', 'POST'])
def login():
    if request.method == 'POST':
        username = request.form['username']
        password = request.form['password']
        with sqlite3.connect('rh_database.db') as conn:
            conn.row_factory = sqlite3.Row
            cursor = conn.cursor()
            cursor.execute("SELECT * FROM usuarios WHERE username = ?", (username,))
            user = cursor.fetchone()
            if user and check_password_hash(user['password'], password):
                session['user'] = user['username']
                session['role'] = user['role']
                return redirect(url_for('index'))
    return render_template_string(LOGIN_HTML)

@app.route('/logout')
def logout():
    session.clear()
    return redirect(url_for('index'))

@app.route('/adicionar_funcionario', methods=['POST'])
def add_emp():
    if session.get('role') == 'admin':
        nome = request.form['nome']
        cpf = request.form['cpf']
        cargo = request.form['cargo']
        salario = float(request.form['salario'])
        with sqlite3.connect('rh_database.db') as conn:
            cursor = conn.cursor()
            cursor.execute("INSERT INTO funcionarios (nome, cpf, cargo, salario_base) VALUES (?, ?, ?, ?)",
                           (nome, cpf, cargo, salario))
            conn.commit()
    return redirect(url_for('index'))

# Handler para renderizar o dashboard com cálculos dinâmicos
@app.route('/dashboard_data')
def dashboard_data():
    # Esta rota interna auxilia na renderização dos dados processados
    with sqlite3.connect('rh_database.db') as conn:
        conn.row_factory = sqlite3.Row
        cursor = conn.cursor()
        cursor.execute("SELECT * FROM funcionarios")
        rows = cursor.fetchall()
        
        calculos = {}
        for row in rows:
            calculos[row['id']] = calcular_pagamento(row['salario_base'])
            
    return rows, calculos

# Ajuste para o template processar os dados no dashboard
@app.route('/dashboard')
def manual_dashboard():
    with sqlite3.connect('rh_database.db') as conn:
        conn.row_factory = sqlite3.Row
        cursor = conn.cursor()
        cursor.execute("SELECT * FROM funcionarios")
        rows = cursor.fetchall()
        
        calculos = {}
        for row in rows:
            calculos[row['id']] = calcular_pagamento(row['salario_base'])
    
    # Injetando dados para o template renderizar
    template = render_template_string(DASHBOARD_HTML, 
                                       funcionarios=rows, 
                                       calculos=calculos,
                                       session=session)
    return template

# Helper para carregar o layout base e injetar no render_template_string
@app.context_processor
def inject_layout():
    def layout_helper():
        return LAYOUT
    return dict(layout=layout_helper)

# Ajuste de rota principal para usar a lógica do dashboard
@app.route('/', methods=['GET', 'POST'])
def index_modified():
    if 'user' not in session:
        return render_template_string(LOGIN_HTML)
    
    with sqlite3.connect('rh_database.db') as conn:
        conn.row_factory = sqlite3.Row
        cursor = conn.cursor()
        cursor.execute("SELECT * FROM funcionarios")
        rows = cursor.fetchall()
        calculos = {}
        for row in rows:
            calculos[row['id']] = calcular_pagamento(row['salario_base'])

    # Renderiza o dashboard diretamente na rota raiz se logado
    return render_template_string(DASHBOARD_HTML, 
                                   funcionarios=rows, 
                                   calculos=calculos, 
                                   session=session)

if __name__ == '__main__':
    # Roda na porta 5000 acessível em toda a rede local (0.0.0.0)
    app.run(host='0.0.0.0', port=5000, debug=True)
